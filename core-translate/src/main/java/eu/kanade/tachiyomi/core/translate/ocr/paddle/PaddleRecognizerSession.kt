package eu.kanade.tachiyomi.core.translate.ocr.paddle

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import eu.kanade.tachiyomi.core.translate.tlog
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * ONNX Runtime wrapper for one PaddleOCR (PP-OCRv5) recognition model + its CTC
 * dictionary. Reads a single text-line crop and returns the decoded string.
 *
 * Pipeline (per PP-OCR's `predict_rec`):
 *  1. Optionally rotate vertical crops 90° so the line runs horizontally.
 *  2. Resize to fixed height 32, keeping aspect (dynamic width).
 *  3. Normalize each channel to [-1, 1] as `(px/255 - 0.5) / 0.5`.
 *  4. Run the model → logits `(1, T, num_classes)`.
 *  5. CTC greedy decode: per-timestep argmax → drop repeats → drop blank (idx 0)
 *     → map remaining indices through the dictionary.
 *
 * **UNVERIFIED knobs** (flip if on-device output is garbage): [INPUT_BGR] channel
 * order (PaddleOCR's own inference feeds BGR; some ONNX ports expect RGB) and
 * the CTC dictionary layout (blank at index 0, trailing space — auto-adapted in
 * [decode]). The load + first decode log the real tensor shapes.
 */
internal class PaddleRecognizerSession private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String,
    private val dict: List<String>,
    /** Fixed input height the model expects (read from its input shape). */
    private val targetH: Int,
) : AutoCloseable {

    /**
     * Recognize the text in [crop]. [vertical] rotates the crop so vertical CJK
     * reads left-to-right before the (horizontal-only) model sees it.
     */
    fun recognize(crop: Bitmap, vertical: Boolean): String {
        val cw = crop.width
        val ch = crop.height
        val chw = preprocess(crop, vertical) ?: return ""
        val tensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(chw.data),
            longArrayOf(1, 3, targetH.toLong(), chw.width.toLong()),
        )
        return try {
            session.run(mapOf(inputName to tensor)).use { outputs ->
                decode(outputs.get(0) as OnnxTensor)
            }.also { text ->
                tlog(TAG) { "crop ${cw}x$ch vertical=$vertical → «${text.take(40)}»" }
            }
        } finally {
            tensor.close()
        }
    }

    private class Chw(val data: FloatArray, val width: Int)

    /** Resize-to-h32 + normalize into a CHW float plane, rotating if [vertical]. */
    private fun preprocess(crop: Bitmap, vertical: Boolean): Chw? {
        if (crop.width <= 0 || crop.height <= 0) return null
        val upright = if (vertical) rotate90Ccw(crop) else crop
        val w = upright.width
        val h = upright.height
        val newW = (targetH.toFloat() * w / h).roundToInt().coerceIn(MIN_W, MAX_W)
        val scaled = Bitmap.createScaledBitmap(upright, newW, targetH, true)
        if (upright !== crop) upright.recycle()

        val plane = newW * targetH
        val pixels = IntArray(plane)
        scaled.getPixels(pixels, 0, newW, 0, 0, newW, targetH)
        if (scaled !== upright) scaled.recycle()

        val chw = FloatArray(3 * plane)
        // ch0/ch1/ch2 are B/G/R when INPUT_BGR (PaddleOCR convention), else R/G/B.
        for (i in 0 until plane) {
            val p = pixels[i]
            val r = Color.red(p) / 127.5f - 1f
            val g = Color.green(p) / 127.5f - 1f
            val b = Color.blue(p) / 127.5f - 1f
            if (INPUT_BGR) {
                chw[i] = b
                chw[plane + i] = g
                chw[2 * plane + i] = r
            } else {
                chw[i] = r
                chw[plane + i] = g
                chw[2 * plane + i] = b
            }
        }
        return Chw(chw, newW)
    }

    private fun rotate90Ccw(src: Bitmap): Bitmap {
        val m = Matrix().apply { postRotate(-90f) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    /** CTC greedy decode of logits `(1, T, C)`. */
    private fun decode(logits: OnnxTensor): String {
        val shape = logits.info.shape
        if (shape.size != 3) {
            tlog(TAG) { "unexpected rec output shape ${shape.joinToString(",")}" }
            return ""
        }
        val t = shape[1].toInt()
        val c = shape[2].toInt()
        if (t <= 0 || c <= 1) return ""
        val buf = logits.floatBuffer
        val sb = StringBuilder()
        var prev = -1
        val row = FloatArray(c)
        for (step in 0 until t) {
            buf.position(step * c)
            buf.get(row, 0, c)
            var best = 0
            var bestVal = row[0]
            for (k in 1 until c) {
                if (row[k] > bestVal) {
                    bestVal = row[k]
                    best = k
                }
            }
            // CTC: keep only indices that differ from the previous step and
            // aren't the blank (index 0).
            if (best != prev && best != 0) sb.append(charFor(best))
            prev = best
        }
        return sb.toString().trim()
    }

    /**
     * Map a CTC index to its character. Index 0 is the blank (handled by the
     * caller). The dictionary occupies 1..dict.size; index dict.size+1 is the
     * appended space (PP-OCR's `use_space_char`). Anything else → "".
     */
    private fun charFor(idx: Int): String {
        val di = idx - 1
        return when {
            di < dict.size -> dict[di]
            di == dict.size -> " "
            else -> ""
        }
    }

    override fun close() {
        runCatching { session.close() }
    }

    companion object {
        private const val TAG = "PaddleRec"
        private const val DEFAULT_H = 48
        private const val MIN_W = 16
        private const val MAX_W = 1536

        // PaddleOCR's predict_rec feeds cv2 BGR images straight through. Flip to
        // false if on-device recognition is garbage (some ONNX ports want RGB).
        private const val INPUT_BGR = true

        fun load(env: OrtEnvironment, recPath: String, dictPath: String): PaddleRecognizerSession {
            val dict = File(dictPath).readLines(Charsets.UTF_8)
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                // Inputs vary in shape run to run; the default arena grows to fit each
                // one and never shrinks, which pushed a single page past 2 GB.
                setCPUArenaAllocator(false)
                setMemoryPatternOptimization(false)
            }
            val session = env.createSession(recPath, opts)
            val inputName = session.inputNames.first()
            // The rec model fixes its input height (PP-OCRv5 = 48); width is
            // dynamic. Read it from the input shape so cn/ko models with
            // different heights both work; fall back to 48.
            val inShape = (session.inputInfo[inputName]?.info as? ai.onnxruntime.TensorInfo)?.shape
            val targetH = inShape?.getOrNull(2)?.toInt()?.takeIf { it > 0 } ?: DEFAULT_H
            tlog(TAG) {
                "loaded Paddle rec; dict=${dict.size} chars, h=$targetH, inputs=" +
                    "${session.inputInfo.keys.joinToString(",")} outputs=" +
                    session.outputInfo.keys.joinToString(",")
            }
            return PaddleRecognizerSession(env, session, inputName, dict, targetH)
        }
    }
}
