package eu.kanade.tachiyomi.core.translate.ocr

/**
 * ML Kit misreads light lettering with a dark outline or glow (white text on a bright
 * background: 별호로 → 떨호로), but reads the same glyphs perfectly once their fills are
 * isolated as black on white. On real pages the bright pixels enclosed by darker ones
 * cover ~15 % of the text box for such lettering, and ~1 % for ordinary dark text (the
 * holes of ㅇ, ㅁ), so anything below [MIN_GLYPH_FRACTION] is not lettering.
 *
 * @return the glyph mask, or null when the crop holds too little enclosed bright fill.
 */
internal fun isolateLightLettering(luma: IntArray, width: Int, height: Int): BooleanArray? {
    if (width <= 0 || height <= 0) return null
    val size = width * height
    val bright = BooleanArray(size)
    for (i in 0 until size) {
        bright[i] = luma[i] > BRIGHT_LUMA
    }

    val queue = IntArray(size)
    var head = 0
    var tail = 0
    fun drain(index: Int) {
        if (bright[index]) {
            bright[index] = false
            queue[tail++] = index
        }
    }
    for (x in 0 until width) {
        drain(x)
        drain((height - 1) * width + x)
    }
    for (y in 0 until height) {
        drain(y * width)
        drain(y * width + width - 1)
    }
    while (head < tail) {
        val index = queue[head++]
        val x = index % width
        val y = index / width
        if (x > 0) drain(index - 1)
        if (x < width - 1) drain(index + 1)
        if (y > 0) drain(index - width)
        if (y < height - 1) drain(index + width)
    }

    var glyphPixels = 0
    for (i in 0 until size) {
        if (bright[i]) glyphPixels++
    }
    if (glyphPixels < MIN_GLYPH_FRACTION * size) return null
    return bright
}

private const val BRIGHT_LUMA = 150
private const val MIN_GLYPH_FRACTION = 0.05f
