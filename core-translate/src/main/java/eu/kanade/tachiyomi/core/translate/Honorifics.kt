package eu.kanade.tachiyomi.core.translate

/**
 * Preserves CJK honorifics / terms of address (san, kun, senpai, sunbae, oppa,
 * noona, …) through machine translation by romanizing them instead of letting
 * the NMT model drop or mistranslate them ("Mr.", "senior", …).
 *
 * Strategy ("protect & restore"): before translating, each known honorific in
 * the source is swapped for a single **private-use Unicode sentinel**
 * (U+E000…); after translating it's swapped back to the romanized form. This is
 * model-agnostic (ML Kit, OPUS, anything).
 *
 * A single private-use codepoint is used (not an ASCII pseudo-word) because NMT
 * either copies it through verbatim or drops it whole — it never partially
 * mangles the way a multi-letter token does (an early "QQA" sentinel came back
 * as "QA", leaving garbage). So:
 *  - Sentinel survived → swap it in place (ideal, positional).
 *  - Sentinel dropped → append the honorific before the trailing punctuation
 *    (fallback; right for the common name+honorific vocative).
 *  - Any stray sentinel char is stripped, so the output is never polluted.
 *
 * It is deliberately a **heuristic**:
 *  - Suffix honorifics (rendered "-san") glue to the preceding word; standalone
 *    terms of address ("oppa") render as plain words.
 *  - It can false-positive when an honorific kana sequence is really part of an
 *    ordinary word (e.g. たくさん "a lot" → "taku-san"). Acceptable for a
 *    user-toggled feature; refine the lexicon if a specific word misfires.
 */
internal object Honorifics {

    /**
     * Per-language source→romanized maps. Entries whose value starts with "-"
     * are **suffixes** (glued to the preceding name); the rest are standalone
     * terms of address. Order doesn't matter here — [protect] always matches
     * the longest source token first (so 先輩 beats 先, 선배님 beats 선배).
     */
    private val JA: Map<String, String> = mapOf(
        "先生" to "-sensei",
        "先輩" to "-senpai",
        "後輩" to "-kouhai",
        "ちゃん" to "-chan",
        "くん" to "-kun",
        "君" to "-kun",
        "さん" to "-san",
        "様" to "-sama",
        "さま" to "-sama",
        "殿" to "-dono",
        "氏" to "-shi",
    )

    private val KO: Map<String, String> = mapOf(
        "선배님" to "-sunbaenim",
        "선배" to "sunbae",
        "오빠" to "oppa",
        "누나" to "noona",
        "언니" to "unnie",
        "형님" to "hyungnim",
        "형" to "hyung",
        "님" to "-nim",
        "씨" to "-ssi",
    )

    private val ZH: Map<String, String> = mapOf(
        "前辈" to "-qianbei",
        "哥哥" to "gege",
        "姐姐" to "jiejie",
        "哥" to "-ge",
        "姐" to "-jie",
    )

    private fun lexicon(lang: String): Map<String, String>? = when (lang) {
        "ja" -> JA
        "ko" -> KO
        "zh" -> ZH
        else -> null
    }

    data class Protected(val text: String, val restore: Map<String, String>)

    /** Replace honorifics in [text] with sentinels; returns the sentinel→form map. */
    fun protect(text: String, lang: String): Protected {
        val lex = lexicon(lang) ?: return Protected(text, emptyMap())
        var working = text
        val restore = LinkedHashMap<String, String>()
        var idx = 0
        // Longest source token first so specific forms win over their prefixes.
        for ((src, rom) in lex.entries.sortedByDescending { it.key.length }) {
            if (!working.contains(src)) continue
            val tag = tagFor(idx++)
            working = working.replace(src, tag)
            restore[tag] = rom
        }
        return Protected(working, restore)
    }

    /** Swap sentinels in [text] back to their romanized honorifics. */
    fun restore(text: String, restore: Map<String, String>): String {
        if (restore.isEmpty()) return text
        var out = text
        val dropped = ArrayList<String>()
        for ((tag, rom) in restore) {
            if (out.contains(tag)) {
                out = out.replace(tag, rom)
                // Glue a suffix honorific to the preceding word ("Tanaka -san"
                // → "Tanaka-san") in case the model spaced the sentinel off.
                if (rom.startsWith("-")) out = out.replace(" $rom", rom)
            } else {
                dropped += rom
            }
        }
        // Strip any stray sentinel the model garbled but didn't drop, so the
        // output is never polluted with a leftover marker.
        out = out.filterNot { it.code in SENTINEL_BASE until SENTINEL_BASE + SENTINEL_COUNT }
        // Re-attach honorifics the model dropped entirely, before the trailing
        // punctuation — the natural spot for a name+honorific vocative.
        for (rom in dropped) out = appendBeforeTrailingPunctuation(out, rom)
        return out
    }

    private fun appendBeforeTrailingPunctuation(text: String, rom: String): String {
        var end = text.length
        while (end > 0 && isTrailing(text[end - 1])) end--
        val head = text.substring(0, end)
        val tail = text.substring(end)
        // Suffix honorifics glue; standalone terms get a space unless head is
        // empty or already ends in a non-word char.
        val sep = if (rom.startsWith("-") || head.isEmpty() || !head.last().isLetterOrDigit()) "" else " "
        return head + sep + rom + tail
    }

    /** Trailing punctuation/whitespace (ASCII + full-width/CJK) to insert in front of. */
    private fun isTrailing(c: Char): Boolean =
        c.isWhitespace() || c in "!?.\")'" || c.code in TRAILING_CODES

    /** Single private-use codepoint per honorific — copied whole or dropped whole. */
    private fun tagFor(i: Int): String = (SENTINEL_BASE + i).toChar().toString()

    private const val SENTINEL_BASE = 0xE000
    private const val SENTINEL_COUNT = 256

    // Full-width / CJK trailing marks: … 。 ！ ？ 」 』 〕 ） ” ’
    private val TRAILING_CODES = intArrayOf(
        0x2026, 0x3002, 0xFF01, 0xFF1F, 0x300D, 0x300F, 0x3015, 0xFF09, 0x201D, 0x2019,
    )
}
