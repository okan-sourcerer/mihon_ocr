package eu.kanade.tachiyomi.core.translate

/**
 * Script detection for the source languages the translation pipeline supports
 * (Japanese, Korean, Chinese).
 *
 * Extracted so the reader's OCR path and the series-info path share one
 * implementation. The reader uses it to skip clusters that are already Latin;
 * series-info translation uses it to decide whether a title/description is
 * translatable at all — which is what keeps us from prompting for a model
 * download on a series that has nothing to translate.
 */
object SourceScript {

    /**
     * True if [text] contains at least one character from a source script we
     * translate (Japanese kana, CJK ideographs, or Korean Hangul).
     *
     * Punctuation-only, number-only, and pure-Latin text return false — so
     * already-English text is correctly reported as having nothing to translate.
     */
    fun containsSourceScript(text: String): Boolean = text.any { it.code.isSourceScript() }

    /**
     * Best-effort source language for [text], or null when it holds no
     * translatable script.
     *
     * Kana and Hangul are decisive. Han-only text is genuinely ambiguous between
     * Japanese and Chinese, so [hint] (normally the source's own language) breaks
     * the tie; absent a usable hint we assume Chinese, because Japanese text of
     * any length almost always carries kana while Chinese is Han throughout.
     */
    fun detect(text: String, hint: String? = null): String? {
        var hasHan = false
        for (ch in text) {
            when (ch.code) {
                in HANGUL_SYLLABLES, in HANGUL_JAMO, in HANGUL_COMPAT_JAMO -> return "ko"
                in KANA -> return "ja"
                in CJK_IDEOGRAPHS, in CJK_EXT_A, in CJK_COMPAT -> hasHan = true
            }
        }
        if (!hasHan) return null
        return hint?.takeIf { it == "ja" || it == "zh" } ?: "zh"
    }

    private fun Int.isSourceScript(): Boolean = this in KANA ||
        this in CJK_EXT_A ||
        this in CJK_IDEOGRAPHS ||
        this in CJK_COMPAT ||
        this in HANGUL_SYLLABLES ||
        this in HANGUL_JAMO ||
        this in HANGUL_COMPAT_JAMO

    private val KANA = 0x3040..0x30FF
    private val CJK_EXT_A = 0x3400..0x4DBF
    private val CJK_IDEOGRAPHS = 0x4E00..0x9FFF
    private val CJK_COMPAT = 0xF900..0xFAFF
    private val HANGUL_SYLLABLES = 0xAC00..0xD7A3
    private val HANGUL_JAMO = 0x1100..0x11FF
    private val HANGUL_COMPAT_JAMO = 0x3130..0x318F
}
