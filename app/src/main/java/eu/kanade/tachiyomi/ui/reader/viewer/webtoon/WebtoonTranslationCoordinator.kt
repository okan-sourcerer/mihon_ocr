package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import eu.kanade.tachiyomi.core.translate.TranslatedBlock
import eu.kanade.tachiyomi.core.translate.TranslationEngine
import eu.kanade.tachiyomi.core.translate.VerticalAlign
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Stitches speech bubbles that a webtoon splits across a page boundary.
 *
 * Each [WebtoonPageHolder] reports its finished OCR result here via [submit].
 * When a page and an adjacent same-chapter page have ink near the shared edge —
 * one side is enough, since half glyphs are often not recognized at all — the
 * two pages are joined at the seam and read as ONE image: each half alone is
 * misread where the cut goes through a bubble or through glyphs, so the joined
 * translation of the two separate results is nonsense. The seam result is split
 * proportionally between the upper page's bottom fragment (bottom-aligned) and
 * the lower page's top fragment (top-aligned). On a continuous strip the pages
 * abut, so the split sentence reads as one bubble.
 *
 * Owned by [WebtoonViewer] so it survives holder recycling. All state is keyed by
 * [ReaderPage] and dropped via [forget] when a holder unbinds.
 */
internal class WebtoonTranslationCoordinator(private val viewer: WebtoonViewer) {

    private class PageEntry(
        var blocks: List<TranslatedBlock>,
        val bitmap: Bitmap,
        val holder: WebtoonPageHolder,
    )

    private val entries = HashMap<ReaderPage, PageEntry>()
    private val seams = HashMap<Pair<ReaderPage, ReaderPage>, Job>()
    private val scope = MainScope()

    /** Called by a holder once it has rendered its own (un-stitched) OCR result. */
    fun submit(page: ReaderPage, blocks: List<TranslatedBlock>, bitmap: Bitmap, holder: WebtoonPageHolder) {
        if (!STITCH_ENABLED) return
        val existing = entries[page]
        // Textless pages re-submit on every scroll; without this they would cancel
        // and restart their seams forever.
        if (existing != null && existing.blocks.isEmpty() && blocks.isEmpty()) return
        entries[page] = PageEntry(blocks, bitmap, holder)
        cancelSeamsOf(page)

        val items = viewer.adapterItems
        val idx = items.indexOf(page)
        if (idx < 0) return
        (items.getOrNull(idx - 1) as? ReaderPage)?.let { trySeam(upper = it, lower = page) }
        (items.getOrNull(idx + 1) as? ReaderPage)?.let { trySeam(upper = page, lower = it) }
    }

    fun forget(page: ReaderPage?) {
        if (page == null) return
        entries.remove(page)
        cancelSeamsOf(page)
    }

    private fun cancelSeamsOf(page: ReaderPage) {
        seams.keys.filterTo(ArrayList()) { it.first === page || it.second === page }.forEach { key ->
            seams.remove(key)?.cancel()
        }
    }

    private fun trySeam(upper: ReaderPage, lower: ReaderPage) {
        if (upper.chapter != lower.chapter) return
        val pair = upper to lower
        if (seams.containsKey(pair)) return
        val up = entries[upper] ?: return
        val lo = entries[lower] ?: return
        if (up.bitmap.width != lo.bitmap.width) return
        val trigger = findSeamBlock(up, lo) ?: return
        seams[pair] = scope.launch { readSeam(upper, lower, up, lo, trigger) }
    }

    private fun findSeamBlock(up: PageEntry, lo: PageEntry): TranslatedBlock? {
        val seamY = up.bitmap.height
        return up.blocks.firstOrNull { nearSeam(it) { ink -> seamY - ink.bottom } }
            ?: lo.blocks.firstOrNull { nearSeam(it) { ink -> ink.top } }
    }

    private inline fun nearSeam(block: TranslatedBlock, distance: (Rect) -> Int): Boolean {
        val ink = union(block.maskRects) ?: return false
        val lh = lineHeight(block)
        return lh > 0f && distance(ink) <= SEAM_EDGE_TOLERANCE_LINES * lh
    }

    private suspend fun readSeam(
        upper: ReaderPage,
        lower: ReaderPage,
        up: PageEntry,
        lo: PageEntry,
        trigger: TranslatedBlock,
    ) {
        try {
            val width = up.bitmap.width
            val upperStrip = min(width, up.bitmap.height)
            val lowerStrip = min(width, lo.bitmap.height)
            val upperOffset = up.bitmap.height - upperStrip
            val joined = withContext(Dispatchers.Default) {
                // Never recycled: after cancellation ML Kit's native task may still read it.
                val bmp = Bitmap.createBitmap(width, upperStrip + lowerStrip, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.drawBitmap(
                    up.bitmap,
                    Rect(0, upperOffset, width, up.bitmap.height),
                    Rect(0, 0, width, upperStrip),
                    null,
                )
                canvas.drawBitmap(
                    lo.bitmap,
                    Rect(0, 0, width, lowerStrip),
                    Rect(0, upperStrip, width, upperStrip + lowerStrip),
                    null,
                )
                bmp
            }
            val blocks = TranslationEngine.translateSeam(
                joined,
                seamY = upperStrip,
                sourceLang = trigger.sourceLang,
                targetLang = TranslationEngine.targetLang,
                characters = viewer.activity.viewModel.translateCharacters(),
            )
            if (entries[upper] !== up || entries[lower] !== lo) return
            applySeamBlocks(upper, lower, up, lo, blocks, upperStrip, lowerStrip, upperOffset)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logcat(LogPriority.WARN, t) { "seam translation failed" }
        }
    }

    private fun applySeamBlocks(
        upper: ReaderPage,
        lower: ReaderPage,
        up: PageEntry,
        lo: PageEntry,
        seamBlocks: List<TranslatedBlock>,
        upperStrip: Int,
        lowerStrip: Int,
        upperOffset: Int,
    ) {
        val width = up.bitmap.width
        val upperArea = Rect(0, 0, width, upperStrip)
        val lowerArea = Rect(0, upperStrip, width, upperStrip + lowerStrip)
        var upBlocks = up.blocks
        var loBlocks = lo.blocks
        for (block in seamBlocks) {
            val upperPart = block.partOn(upperArea, upperOffset)
            val lowerPart = block.partOn(lowerArea, -upperStrip)
            if (upperPart == null && lowerPart == null) continue
            val split = splitSeamText(block, upperPart, lowerPart)
            if (upperPart != null) {
                val part = upperPart.copy(translatedText = split.upperText, verticalAlign = split.upperAlign)
                upBlocks = dropIntersecting(upBlocks, part) + part
            }
            if (lowerPart != null) {
                val part = lowerPart.copy(translatedText = split.lowerText, verticalAlign = split.lowerAlign)
                loBlocks = dropIntersecting(loBlocks, part) + part
            }
        }
        if (upBlocks !== up.blocks) {
            up.blocks = upBlocks
            up.holder.applyStitch(upper, upBlocks, up.bitmap)
        }
        if (loBlocks !== lo.blocks) {
            lo.blocks = loBlocks
            lo.holder.applyStitch(lower, loBlocks, lo.bitmap)
        }
    }

    private class SeamSplit(
        val upperText: String,
        val lowerText: String,
        val upperAlign: VerticalAlign,
        val lowerAlign: VerticalAlign,
    )

    private fun splitSeamText(
        block: TranslatedBlock,
        upperPart: TranslatedBlock?,
        lowerPart: TranslatedBlock?,
    ): SeamSplit {
        if (upperPart == null || lowerPart == null) {
            val text = block.translatedText
            return if (upperPart != null) {
                SeamSplit(text, "", VerticalAlign.CENTER, VerticalAlign.TOP)
            } else {
                SeamSplit("", text, VerticalAlign.BOTTOM, VerticalAlign.CENTER)
            }
        }
        val above = union(upperPart.maskRects)?.height()?.toFloat() ?: 0f
        val below = union(lowerPart.maskRects)?.height()?.toFloat() ?: 0f
        val lineHeight = lineHeight(block)
        // A side with less than most of one line carries no readable fragment; its
        // half glyphs would only produce garbage, so the whole text goes to the other.
        // Short unspaced text would be cut into unreadable letters, so it goes whole too.
        val text = block.translatedText
        val shortUnspaced = !text.contains(' ') && text.length < MIN_UNSPACED_SPLIT_CHARS
        if (lineHeight > 0f && (min(above, below) < SEAM_MIN_SIDE_RATIO * lineHeight || shortUnspaced)) {
            return if (above >= below) {
                SeamSplit(block.translatedText, "", VerticalAlign.CENTER, VerticalAlign.TOP)
            } else {
                SeamSplit("", block.translatedText, VerticalAlign.BOTTOM, VerticalAlign.CENTER)
            }
        }
        val ratio = if (above + below > 0f) above / (above + below) else 0.5f
        val (upperText, lowerText) = splitAtRatio(block.translatedText, ratio)
        return SeamSplit(upperText, lowerText, VerticalAlign.BOTTOM, VerticalAlign.TOP)
    }

    /** Clip this block's ink and box to [pageArea] of the joined bitmap, shifted by [dy]. */
    private fun TranslatedBlock.partOn(pageArea: Rect, dy: Int): TranslatedBlock? {
        val masks = maskRects.mapNotNull { clipRect(it, pageArea) }
            .map { Rect(it.left, it.top + dy, it.right, it.bottom + dy) }
        if (masks.isEmpty()) return null
        val box = clipRect(boundingBox, pageArea)
            ?.let { Rect(it.left, it.top + dy, it.right, it.bottom + dy) }
            ?: union(masks)!!
        return copy(boundingBox = box, maskRects = masks)
    }

    /** Split [text] at the word boundary nearest [ratio] of its length; by character when wordless. */
    private fun splitAtRatio(text: String, ratio: Float): Pair<String, String> {
        val words = text.split(" ").filter { it.isNotEmpty() }
        if (words.size < 2) {
            val idx = (text.length * ratio).roundToInt().coerceIn(0, text.length)
            return text.substring(0, idx) to text.substring(idx)
        }
        val total = text.length.toFloat()
        var acc = 0
        var splitIdx = words.size - 1
        for (i in words.indices) {
            acc += words[i].length + 1
            if (acc / total >= ratio) {
                splitIdx = i + 1
                break
            }
        }
        splitIdx = splitIdx.coerceIn(1, words.size - 1)
        return words.subList(0, splitIdx).joinToString(" ") to words.subList(splitIdx, words.size).joinToString(" ")
    }

    private fun dropIntersecting(blocks: List<TranslatedBlock>, part: TranslatedBlock): List<TranslatedBlock> {
        val ink = union(part.maskRects) ?: return blocks
        return blocks.filterNot { existing ->
            val existingInk = union(existing.maskRects) ?: return@filterNot false
            Rect.intersects(existingInk, ink)
        }
    }

    private fun clipRect(rect: Rect, clip: Rect): Rect? {
        val out = Rect()
        if (!out.setIntersect(rect, clip) || out.isEmpty) return null
        return out
    }

    private fun union(rects: List<Rect>): Rect? {
        if (rects.isEmpty()) return null
        val out = Rect(rects.first())
        for (i in 1 until rects.size) out.union(rects[i])
        return out
    }

    private fun lineHeight(block: TranslatedBlock): Float {
        val sizes = block.maskRects.map { min(it.width(), it.height()) }.sorted()
        if (sizes.isEmpty()) return 0f
        return sizes[sizes.size / 2].toFloat()
    }

    companion object {
        /**
         * Master switch for cross-page stitching. Flip to false to fall back to
         * pure per-page translation (useful to isolate whether stitching is
         * behind any rendering/throughput issue).
         */
        private const val STITCH_ENABLED = true

        /** Ink within this many line heights of the cut counts as a split bubble. */
        private const val SEAM_EDGE_TOLERANCE_LINES = 1.5f

        /** Smaller side below this fraction of a line height gets no text of its own. */
        private const val SEAM_MIN_SIDE_RATIO = 0.6f

        /** Unspaced text shorter than this is never split between characters. */
        private const val MIN_UNSPACED_SPLIT_CHARS = 16
    }
}
