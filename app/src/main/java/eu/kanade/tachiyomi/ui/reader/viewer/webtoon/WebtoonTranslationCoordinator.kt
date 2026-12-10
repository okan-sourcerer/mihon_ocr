package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.graphics.Rect
import eu.kanade.tachiyomi.core.translate.SourceScript
import eu.kanade.tachiyomi.core.translate.TranslatedBlock
import eu.kanade.tachiyomi.core.translate.TranslationEngine
import eu.kanade.tachiyomi.core.translate.VerticalAlign
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

/**
 * Stitches speech bubbles that a webtoon splits across a page boundary.
 *
 * Each [WebtoonPageHolder] reports its finished OCR result here via [submit].
 * When a page and an adjacent same-chapter page each have a cluster touching the
 * shared edge, and the two clusters line up (same orientation/language, x-overlap,
 * similar line height), the two source fragments are merged, re-translated as one
 * string, and the result is split proportionally between the upper page's bottom
 * fragment (bottom-aligned) and the lower page's top fragment (top-aligned). On a
 * continuous strip the pages abut, so the split sentence reads as one bubble.
 *
 * Owned by [WebtoonViewer] so it survives holder recycling. All state is keyed by
 * [ReaderPage] and dropped via [forget] when a holder unbinds.
 */
internal class WebtoonTranslationCoordinator(private val viewer: WebtoonViewer) {

    private class PageEntry(
        var blocks: List<TranslatedBlock>,
        val bmpW: Int,
        val bmpH: Int,
        val holder: WebtoonPageHolder,
    )

    private val entries = HashMap<ReaderPage, PageEntry>()
    private val scope = MainScope()

    /** Boundaries (upper,lower) with a re-translation in flight, to dedupe. */
    private val stitching = HashSet<Pair<ReaderPage, ReaderPage>>()

    /** Called by a holder once it has rendered its own (un-stitched) OCR result. */
    fun submit(page: ReaderPage, blocks: List<TranslatedBlock>, bmpW: Int, bmpH: Int, holder: WebtoonPageHolder) {
        if (!STITCH_ENABLED) return
        entries[page] = PageEntry(blocks, bmpW, bmpH, holder)

        val items = viewer.adapterItems
        val idx = items.indexOf(page)
        if (idx < 0) return
        (items.getOrNull(idx - 1) as? ReaderPage)?.let { tryStitch(upper = it, lower = page) }
        (items.getOrNull(idx + 1) as? ReaderPage)?.let { tryStitch(upper = page, lower = it) }
    }

    fun forget(page: ReaderPage?) {
        if (page != null) entries.remove(page)
    }

    private fun tryStitch(upper: ReaderPage, lower: ReaderPage) {
        if (upper.chapter != lower.chapter) return
        val up = entries[upper] ?: return
        val lo = entries[lower] ?: return

        val pair = findPair(up, lo) ?: return
        val (ui, li) = pair

        val boundary = upper to lower
        if (!stitching.add(boundary)) return // already stitching this boundary

        scope.launch {
            try {
                stitchPair(upper, lower, up, lo, ui, li)
            } finally {
                stitching.remove(boundary)
            }
        }
    }

    private suspend fun stitchPair(
        upper: ReaderPage,
        lower: ReaderPage,
        up: PageEntry,
        lo: PageEntry,
        ui: Int,
        li: Int,
    ) {
        val upBlk = up.blocks[ui]
        val loBlk = lo.blocks[li]
        val joined = SourceScript.joinLines(listOf(upBlk.originalText, loBlk.originalText), upBlk.sourceLang)
        val merged = runCatching {
            TranslationEngine.translateBubble(joined, upBlk.sourceLang, TARGET)
        }.getOrNull() ?: return

        val upH = upBlk.boundingBox.height().toFloat()
        val loH = loBlk.boundingBox.height().toFloat()
        val ratio = if (upH + loH > 0f) upH / (upH + loH) else 0.5f
        val (upText, loText) = splitAtRatio(merged, ratio)

        val newUp = up.blocks.toMutableList().also {
            it[ui] = upBlk.copy(translatedText = upText, verticalAlign = VerticalAlign.BOTTOM)
        }
        val newLo = lo.blocks.toMutableList().also {
            it[li] = loBlk.copy(translatedText = loText, verticalAlign = VerticalAlign.TOP)
        }
        up.blocks = newUp
        lo.blocks = newLo
        up.holder.applyStitch(upper, newUp)
        lo.holder.applyStitch(lower, newLo)
    }

    /**
     * Find the (upper-bottom, lower-top) cluster pair to stitch, or null. Only
     * the single cluster *closest to the shared edge* on each page is considered
     * — a split bubble sits flush against the page cut, so anything not flush is
     * not a continuation and must not be merged (that would both garble text and
     * pile spurious re-translations onto the engine). Skips already-stitched
     * (non-CENTER) clusters to avoid re-stitching.
     */
    private fun findPair(up: PageEntry, lo: PageEntry): Pair<Int, Int>? {
        val upTol = edgeTol(up.bmpH)
        val loTol = edgeTol(lo.bmpH)

        val ui = up.blocks.indices
            .filter { up.blocks[it].isStitchCandidate() }
            .filter { up.bmpH - union(up.blocks[it].maskRects).bottom <= upTol }
            .maxByOrNull { union(up.blocks[it].maskRects).bottom } ?: return null
        val li = lo.blocks.indices
            .filter { lo.blocks[it].isStitchCandidate() }
            .filter { union(lo.blocks[it].maskRects).top <= loTol }
            .minByOrNull { union(lo.blocks[it].maskRects).top } ?: return null

        val ub = up.blocks[ui]
        val lb = lo.blocks[li]
        if (ub.isVertical != lb.isVertical) return null
        if (ub.sourceLang != lb.sourceLang) return null

        val ur = union(ub.maskRects)
        val lr = union(lb.maskRects)
        val overlap = (min(ur.right, lr.right) - max(ur.left, lr.left)).toFloat()
        if (overlap <= 0f) return null
        val narrower = min(ur.width(), lr.width()).toFloat()
        if (narrower <= 0f || overlap / narrower < MIN_X_OVERLAP) return null

        val uh = medianLineHeight(ub.maskRects)
        val lh = medianLineHeight(lb.maskRects)
        if (uh <= 0f || lh <= 0f) return null
        if (max(uh, lh) / min(uh, lh) > MAX_LINE_HEIGHT_RATIO) return null

        return ui to li
    }

    private fun TranslatedBlock.isStitchCandidate(): Boolean =
        verticalAlign == VerticalAlign.CENTER && maskRects.isNotEmpty()

    private fun edgeTol(bmpH: Int): Float = (bmpH * EDGE_FRACTION).coerceIn(EDGE_MIN_PX, EDGE_MAX_PX)

    /** Split [text] at the word boundary nearest [ratio] of its length (upper share). */
    private fun splitAtRatio(text: String, ratio: Float): Pair<String, String> {
        val words = text.split(" ").filter { it.isNotEmpty() }
        if (words.size <= 1) return text to ""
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
        val upper = words.subList(0, splitIdx).joinToString(" ")
        val lower = words.subList(splitIdx, words.size).joinToString(" ")
        return upper to lower
    }

    private fun union(rects: List<Rect>): Rect {
        val out = Rect(rects.first())
        for (i in 1 until rects.size) out.union(rects[i])
        return out
    }

    private fun medianLineHeight(rects: List<Rect>): Float {
        val heights = rects.map { it.height() }.sorted()
        return heights[heights.size / 2].toFloat()
    }

    companion object {
        /**
         * Master switch for cross-page stitching. Flip to false to fall back to
         * pure per-page translation (useful to isolate whether stitching is
         * behind any rendering/throughput issue).
         */
        private const val STITCH_ENABLED = true

        private const val TARGET = "en"

        /**
         * A cluster counts as edge-touching if within this fraction of page
         * height of the boundary, clamped to [EDGE_MIN_PX]..[EDGE_MAX_PX]. A real
         * split bubble's ink is flush against the cut, so this is intentionally
         * tight — a loose band makes ordinary near-edge text falsely pair.
         */
        private const val EDGE_FRACTION = 0.005f
        private const val EDGE_MIN_PX = 6f
        private const val EDGE_MAX_PX = 24f

        /** Minimum horizontal overlap (fraction of the narrower box) to pair. */
        private const val MIN_X_OVERLAP = 0.4f

        /** Max ratio between the two clusters' line heights to consider them one bubble. */
        private const val MAX_LINE_HEIGHT_RATIO = 1.5f
    }
}
