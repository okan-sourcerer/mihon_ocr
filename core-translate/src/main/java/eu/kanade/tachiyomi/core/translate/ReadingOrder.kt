package eu.kanade.tachiyomi.core.translate

import kotlin.math.max
import kotlin.math.min

/**
 * Sorts text lines into reading order by first grouping them into bands (rows of
 * horizontal text, columns of vertical text), then ordering each band along the
 * reading direction. Sorting by edge alone puts two fragments of one OCR line in
 * the wrong order when their tops (or lefts) differ by a pixel.
 *
 * [across] is a line's extent across the reading direction (its vertical span for
 * horizontal text), [along] its start along it. Bands run in increasing order of
 * [across], or decreasing when [bandsReversed] (vertical columns read right to left).
 */
internal fun <T> List<T>.sortedInBands(
    across: (T) -> IntRange,
    along: (T) -> Int,
    bandsReversed: Boolean,
): List<T> {
    val bandOrder = if (bandsReversed) {
        compareByDescending<T> { across(it).last }
    } else {
        compareBy { across(it).first }
    }
    val bands = mutableListOf<Band<T>>()
    for (line in sortedWith(bandOrder)) {
        val span = across(line)
        val band = bands.lastOrNull()?.takeIf { it.overlapsEnough(span) }
        if (band != null) {
            band.add(line, span)
        } else {
            bands += Band(line, span)
        }
    }
    return bands.flatMap { band -> band.lines.sortedBy(along) }
}

private class Band<T>(first: T, firstSpan: IntRange) {
    val lines = mutableListOf(first)
    private var start = firstSpan.first
    private var end = firstSpan.last

    /**
     * Same band when the spans overlap by at least half of the longer one. Half of
     * the shorter would let a block box spanning two columns (CTD merges them)
     * swallow one of its neighbours.
     */
    fun overlapsEnough(span: IntRange): Boolean {
        val overlap = min(end, span.last) - max(start, span.first)
        val longer = max(end - start, span.last - span.first)
        return longer > 0 && overlap * 2 >= longer
    }

    fun add(line: T, span: IntRange) {
        lines += line
        start = min(start, span.first)
        end = max(end, span.last)
    }
}
