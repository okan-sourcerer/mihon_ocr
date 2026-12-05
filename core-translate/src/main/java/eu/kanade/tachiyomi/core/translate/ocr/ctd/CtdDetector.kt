package eu.kanade.tachiyomi.core.translate.ocr.ctd

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import eu.kanade.tachiyomi.core.translate.tlog
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Comic Text Detector — a manga-trained ONNX model that finds text **regions**
 * (language-agnostic). We use only its first output (`blks`, raw YOLOv5
 * predictions) to get block boxes; the `mask`/`lines_map` outputs are ignored
 * in v1. Returned rects are in source-bitmap coordinates.
 *
 * NOTE: preprocessing/NMS follow the documented `comic-text-detector` pipeline
 * (1024 letterbox, RGB/255, YOLOv5 NMS). The exact `blks` tensor shape and
 * output order are confirmed at load via the probe logs below — verify on the
 * first on-device run.
 */
internal class CtdDetector private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String,
    private val outputNames: List<String>,
) : AutoCloseable {

    /**
     * Detect text boxes in [bitmap], in source coordinates. Prefers **line-level**
     * boxes from the `lines_map` output (DB postprocess) so a recognizer that
     * reads one line at a time (PaddleOCR) gets proper crops; falls back to the
     * coarser block-level `blks` boxes when `lines_map` is absent/empty.
     */
    fun detect(bitmap: Bitmap): List<Rect> {
        val srcW = bitmap.width
        val srcH = bitmap.height
        if (srcW <= 0 || srcH <= 0) return emptyList()
        val shortSide = min(srcW, srcH)
        val longSide = max(srcW, srcH)
        if (longSide <= shortSide * TILE_ASPECT) return detectTile(bitmap)

        // A webtoon strip letterboxed whole into 1024² shrinks its text below
        // what the model can see (720×6000 → 123×1024). Detect in overlapping
        // tiles along the long side instead, then merge boxes the overlaps saw twice.
        val vertical = srcH >= srcW
        val tileLen = (shortSide * TILE_LENGTH_RATIO).roundToInt()
        val stride = (tileLen * (1f - TILE_OVERLAP)).roundToInt().coerceAtLeast(1)
        val boxes = ArrayList<Rect>()
        var start = 0
        while (true) {
            val end = min(start + tileLen, longSide)
            val tile = if (vertical) {
                Bitmap.createBitmap(bitmap, 0, start, srcW, end - start)
            } else {
                Bitmap.createBitmap(bitmap, start, 0, end - start, srcH)
            }
            try {
                detectTile(tile).forEach { r ->
                    if (vertical) r.offset(0, start) else r.offset(start, 0)
                    boxes += r
                }
            } finally {
                if (tile !== bitmap) tile.recycle()
            }
            if (end >= longSide) break
            start = min(start + stride, longSide - tileLen)
        }
        val merged = mergeOverlapping(boxes)
        tlog(TAG) { "CTD tiled ${srcW}x$srcH: ${boxes.size} boxes → ${merged.size} after merge" }
        return merged
    }

    /** Union boxes that cover mostly the same ink (seen by two overlapping tiles). */
    private fun mergeOverlapping(input: List<Rect>): List<Rect> {
        val boxes = input.map { Rect(it) }.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            outer@ for (i in boxes.indices) {
                for (j in i + 1 until boxes.size) {
                    val a = boxes[i]
                    val b = boxes[j]
                    val inter = Rect()
                    if (!inter.setIntersect(a, b)) continue
                    val smaller = min(a.width().toLong() * a.height(), b.width().toLong() * b.height())
                    if (smaller > 0 && inter.width().toLong() * inter.height() >= TILE_MERGE_OVERLAP * smaller) {
                        a.union(b)
                        boxes.removeAt(j)
                        changed = true
                        break@outer
                    }
                }
            }
        }
        return boxes
    }

    private fun detectTile(bitmap: Bitmap): List<Rect> {
        val srcW = bitmap.width
        val srcH = bitmap.height

        // Letterbox, top-left aligned (content at origin, pad on right/bottom)
        // so box coords invert as simply `coord / scale` with no pad offset —
        // matching the reference postprocess, which doesn't subtract padding.
        val scale = min(INPUT.toFloat() / srcW, INPUT.toFloat() / srcH)
        val newW = (srcW * scale).roundToInt().coerceAtLeast(1)
        val newH = (srcH * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, newW, newH, true)

        val chw = FloatArray(3 * INPUT * INPUT)
        java.util.Arrays.fill(chw, PAD_VALUE)
        val plane = INPUT * INPUT
        val pixels = IntArray(newW * newH)
        scaled.getPixels(pixels, 0, newW, 0, 0, newW, newH)
        for (y in 0 until newH) {
            for (x in 0 until newW) {
                val p = pixels[y * newW + x]
                val o = y * INPUT + x
                chw[o] = Color.red(p) / 255f
                chw[plane + o] = Color.green(p) / 255f
                chw[2 * plane + o] = Color.blue(p) / 255f
            }
        }
        if (scaled !== bitmap) scaled.recycle()

        val input = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(chw),
            longArrayOf(1, 3, INPUT.toLong(), INPUT.toLong()),
        )
        val result = try {
            session.run(mapOf(inputName to input)).use { outputs ->
                val lines = decodeLines(outputs, scale, srcW, srcH)
                if (lines.isNotEmpty()) {
                    lines to "lines"
                } else {
                    decodeBoxes(outputs.get(0) as OnnxTensor, scale, srcW, srcH) to "blks"
                }
            }
        } finally {
            input.close()
        }
        val (boxes, source) = result
        tlog(TAG) {
            "CTD detected ${boxes.size} boxes via $source (${srcW}x$srcH, scale=${"%.3f".format(scale)}): " +
                boxes.joinToString { "${it.width()}x${it.height()}@(${it.left},${it.top})" }
        }
        return boxes
    }

    /**
     * DB-style decode of the `lines_map` probability map into line boxes.
     * Mirrors comic-text-detector's `SegDetectorRepresenter` (thresh 0.3,
     * box_thresh 0.6, unclip 1.5) but with axis-aligned connected components
     * instead of OpenCV contours — the downstream pipeline only needs [Rect]s.
     *
     * Returns empty when there is no usable `lines_map` output (older export),
     * letting [detect] fall back to block-level boxes.
     */
    private fun decodeLines(
        outputs: OrtSession.Result,
        scale: Float,
        srcW: Int,
        srcH: Int,
    ): List<Rect> {
        val idx = linesOutputIndex() ?: return emptyList()
        val tensor = runCatching { outputs.get(idx) as? OnnxTensor }.getOrNull() ?: return emptyList()
        val shape = tensor.info.shape
        if (shape.size < 2) return emptyList()
        val mapH = shape[shape.size - 2].toInt()
        val mapW = shape[shape.size - 1].toInt()
        if (mapW <= 0 || mapH <= 0) return emptyList()
        val n = mapW * mapH
        val probs = FloatArray(n)
        // First channel only (lines_map is single-channel; multi-channel exports
        // put the text-line probability in plane 0).
        tensor.floatBuffer.duplicate().apply { rewind() }.get(probs, 0, n)

        // map → 1024 canvas → source: factor folds both scalings together.
        val factorX = INPUT.toFloat() / (mapW * scale)
        val factorY = INPUT.toFloat() / (mapH * scale)

        val bin = BooleanArray(n) { probs[it] > DB_THRESH }
        val visited = BooleanArray(n)
        val stack = IntArray(n)
        val boxes = ArrayList<Rect>()

        for (start in 0 until n) {
            if (!bin[start] || visited[start]) continue
            var sp = 0
            stack[sp++] = start
            visited[start] = true
            var minX = Int.MAX_VALUE
            var minY = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var maxY = Int.MIN_VALUE
            var sumProb = 0f
            var count = 0
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % mapW
                val y = p / mapW
                sumProb += probs[p]
                count++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                if (x > 0) sp = stack.pushIf(bin, visited, p - 1, sp)
                if (x < mapW - 1) sp = stack.pushIf(bin, visited, p + 1, sp)
                if (y > 0) sp = stack.pushIf(bin, visited, p - mapW, sp)
                if (y < mapH - 1) sp = stack.pushIf(bin, visited, p + mapW, sp)
            }
            val w = maxX - minX + 1
            val h = maxY - minY + 1
            if (min(w, h) < DB_MIN_SIZE) continue
            if (sumProb / count < DB_BOX_THRESH) continue

            // Unclip: expand outward by area*ratio/perimeter (Vatti offset, but
            // axis-aligned), so the box covers the glyph ink the map shrinks.
            val d = (w.toFloat() * h * DB_UNCLIP_RATIO / (2f * (w + h))).roundToInt()
            boxes += Rect(
                ((minX - d) * factorX).roundToInt().coerceIn(0, srcW),
                ((minY - d) * factorY).roundToInt().coerceIn(0, srcH),
                ((maxX + d) * factorX).roundToInt().coerceIn(0, srcW),
                ((maxY + d) * factorY).roundToInt().coerceIn(0, srcH),
            )
        }
        return boxes.filter { it.width() > 1 && it.height() > 1 }
    }

    /** Push neighbour [p] onto the flood-fill [stack] if foreground & unvisited. */
    private fun IntArray.pushIf(
        bin: BooleanArray,
        visited: BooleanArray,
        p: Int,
        sp: Int,
    ): Int {
        if (!bin[p] || visited[p]) return sp
        visited[p] = true
        this[sp] = p
        return sp + 1
    }

    /** Index of the `lines_map` output: by name, else the 3rd output (blks,mask,lines). */
    private fun linesOutputIndex(): Int? {
        val named = outputNames.indexOfFirst { it.contains("line", ignoreCase = true) }
        if (named >= 0) return named
        return if (outputNames.size >= 3) 2 else null
    }

    /** YOLOv5 decode + NMS over `blks` = [1, N, 5+nc] (cx,cy,w,h,obj,cls...). */
    private fun decodeBoxes(blks: OnnxTensor, scale: Float, srcW: Int, srcH: Int): List<Rect> {
        val shape = blks.info.shape // [1, N, C]
        if (shape.size != 3) {
            tlog(TAG) { "unexpected blks shape ${shape.joinToString(",")}; skipping" }
            return emptyList()
        }
        val n = shape[1].toInt()
        val c = shape[2].toInt()
        if (n <= 0 || c < 5) return emptyList()
        val buf = blks.floatBuffer
        val row = FloatArray(c)

        val cands = ArrayList<Box>()
        for (i in 0 until n) {
            buf.position(i * c)
            buf.get(row, 0, c)
            val obj = row[4]
            if (obj < CONF_THRESH) continue
            var clsMax = if (c > 5) row[5] else 1f
            for (k in 6 until c) if (row[k] > clsMax) clsMax = row[k]
            val score = obj * clsMax
            if (score < CONF_THRESH) continue
            val cx = row[0]
            val cy = row[1]
            val w = row[2]
            val h = row[3]
            cands += Box(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f, score)
        }
        if (cands.isEmpty()) return emptyList()
        cands.sortByDescending { it.score }

        // Greedy NMS.
        val kept = ArrayList<Box>()
        val removed = BooleanArray(cands.size)
        for (i in cands.indices) {
            if (removed[i]) continue
            val a = cands[i]
            kept += a
            for (j in i + 1 until cands.size) {
                if (removed[j]) continue
                if (iou(a, cands[j]) > NMS_THRESH) removed[j] = true
            }
        }

        return kept.map { b ->
            Rect(
                (b.x1 / scale).roundToInt().coerceIn(0, srcW),
                (b.y1 / scale).roundToInt().coerceIn(0, srcH),
                (b.x2 / scale).roundToInt().coerceIn(0, srcW),
                (b.y2 / scale).roundToInt().coerceIn(0, srcH),
            )
        }.filter { it.width() > 1 && it.height() > 1 }
    }

    private class Box(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val score: Float,
    )

    private fun iou(a: Box, b: Box): Float {
        val ix1 = max(a.x1, b.x1)
        val iy1 = max(a.y1, b.y1)
        val ix2 = min(a.x2, b.x2)
        val iy2 = min(a.y2, b.y2)
        val iw = (ix2 - ix1).coerceAtLeast(0f)
        val ih = (iy2 - iy1).coerceAtLeast(0f)
        val inter = iw * ih
        val areaA = (a.x2 - a.x1).coerceAtLeast(0f) * (a.y2 - a.y1).coerceAtLeast(0f)
        val areaB = (b.x2 - b.x1).coerceAtLeast(0f) * (b.y2 - b.y1).coerceAtLeast(0f)
        val union = areaA + areaB - inter
        return if (union <= 0f) 0f else inter / union
    }

    override fun close() {
        runCatching { session.close() }
    }

    companion object {
        private const val TAG = "CtdDetector"
        private const val INPUT = 1024
        private const val PAD_VALUE = 114f / 255f

        // Lowered from the reference's 0.4: we use only `blks` (no DB/mask
        // refinement), so a looser confidence keeps small/short lines (e.g. a
        // 5-char trailing line) that would otherwise be dropped before NMS.
        // If this surfaces too many junk boxes, raise it back toward 0.4.
        private const val CONF_THRESH = 0.25f

        // Slightly less aggressive than the reference's 0.35 so two distinct
        // nearby bubbles aren't merged away. Lower it if duplicate boxes appear.
        private const val NMS_THRESH = 0.45f

        // DB postprocess for the lines_map output (matches the reference
        // SegDetectorRepresenter; box_thresh 0.6 as used in CTD's inference.py).
        private const val DB_THRESH = 0.3f
        private const val DB_BOX_THRESH = 0.6f
        private const val DB_UNCLIP_RATIO = 1.5f
        private const val DB_MIN_SIZE = 3

        // Tile pages whose long side exceeds this × the short side.
        private const val TILE_ASPECT = 1.8f

        // Tile length along the long side (× the short side), and how much
        // neighbouring tiles overlap so a line cut by one edge is whole in the other.
        private const val TILE_LENGTH_RATIO = 1.4f
        private const val TILE_OVERLAP = 0.3f

        // Boxes from neighbouring tiles overlapping this much (of the smaller) are one.
        private const val TILE_MERGE_OVERLAP = 0.5f

        fun load(env: OrtEnvironment, modelPath: String): CtdDetector {
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                // Inputs vary in shape run to run; the default arena grows to fit each
                // one and never shrinks, which pushed a single page past 2 GB.
                setCPUArenaAllocator(false)
                setMemoryPatternOptimization(false)
            }
            val session = env.createSession(modelPath, opts)
            val inputName = session.inputNames.first()
            val outputNames = session.outputInfo.keys.toList()
            tlog(TAG) {
                "loaded CTD; inputs=${session.inputInfo.keys.joinToString(",")} " +
                    "outputs=${outputNames.joinToString(",")}"
            }
            return CtdDetector(env, session, inputName, outputNames)
        }
    }
}
