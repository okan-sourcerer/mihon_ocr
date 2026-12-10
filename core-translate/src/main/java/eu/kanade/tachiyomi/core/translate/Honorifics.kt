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
 *    ordinary word. Each [Term] carries guards for the common cases (たくさん,
 *    ちゃんと, 君 as "you"…); add one when a specific word misfires.
 */
internal object Honorifics {

    /**
     * One lexicon entry: source token → romanized form. Forms starting with "-"
     * are **suffixes** (glued to the preceding name); the rest are standalone
     * terms of address. Order doesn't matter — [protect] always matches the
     * longest source token first (so 先輩 beats 先, 선배님 beats 선배).
     * A match is skipped when the character right before it
     * is in [notAfterChars], when the text right after it starts with one of
     * [notBefore], or (with [nameBefore]) when no kanji/katakana name precedes
     * it. These guards carve out the everyday words that contain an honorific's
     * kana: ちゃんと, たくさん, 君 meaning "you", 彼氏, 様子, 날씨, 인형, 형태…
     */
    private class Term(
        val src: String,
        val rom: String,
        val notAfterChars: String = "",
        val notBefore: List<String> = emptyList(),
        val nameBefore: Boolean = false,
        /**
         * When set, [notBefore] applies only if the match follows one of these
         * characters (or punctuation / the start): ゆいちゃんと is "with Yui-chan",
         * while もっとちゃんと and a sentence-initial ちゃんと are the adverb.
         */
        val notBeforeOnlyAfter: String? = null,
    )

    private val JA: List<Term> = listOf(
        Term("先生", "-sensei"),
        Term("先輩", "-senpai"),
        Term("後輩", "-kouhai"),
        Term(
            "ちゃん",
            "-chan",
            notBefore = listOf("と"),
            notBeforeOnlyAfter = "はがをにもとでてっよねらしくりおのへや",
        ),
        Term("くん", "-kun"),
        Term("君", "-kun", notAfterChars = "諸", notBefore = listOf("主", "臨"), nameBefore = true),
        Term("さん", "-san", notAfterChars = "く"),
        Term(
            "様",
            "-sama",
            notAfterChars = "同模仕異多有一今左外文紋",
            notBefore = listOf("子", "々", "相", "式", "態"),
        ),
        Term("さま", "-sama", notAfterChars = "らり", notBefore = listOf("ざ", "す", "る", "れ", "ら", "ろ", "っ")),
        Term("殿", "-dono", notBefore = listOf("下", "堂")),
        Term("氏", "-shi", notAfterChars = "彼", notBefore = listOf("名", "族")),
    )

    private val KO: List<Term> = listOf(
        Term("선배님", "-sunbaenim"),
        Term("선배", "sunbae"),
        Term("오빠", "oppa"),
        Term("누나", "noona"),
        Term("언니", "unnie"),
        Term("형님", "hyungnim"),
        Term(
            "형",
            "hyung",
            notAfterChars = "인모체원대소외유변정성중신구동선지전곡기거조",
            notBefore = listOf("태", "식", "사", "제", "편", "성", "상", "벌", "광", "법", "량", "용", "세", "평", "질"),
        ),
        Term("님", "-nim"),
        Term(
            "씨",
            "-ssi",
            notAfterChars = "날솜글말맵불음저가",
            notBefore = listOf("발", "앗", "름", "족", "뿌"),
        ),
    )

    private val ZH: List<Term> = listOf(
        Term("前辈", "-qianbei"),
        Term("哥哥", "gege"),
        Term("姐姐", "jiejie"),
        Term("哥", "-ge", notBefore = listOf("们")),
        Term("姐", "-jie", notBefore = listOf("妹", "们")),
    )

    private fun lexicon(lang: String): List<Term>? = when (lang) {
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
        for (term in lex.sortedByDescending { it.src.length }) {
            if (!working.contains(term.src)) continue
            val tag = tagFor(idx)
            val replaced = replaceGuarded(working, term, tag)
            if (replaced == working) continue
            working = replaced
            restore[tag] = term.rom
            idx++
        }
        return Protected(working, restore)
    }

    private fun replaceGuarded(text: String, term: Term, tag: String): String {
        val sb = StringBuilder(text.length)
        var from = 0
        while (true) {
            val at = text.indexOf(term.src, from)
            if (at < 0) break
            val end = at + term.src.length
            val prev = text.getOrNull(at - 1)
            val beforeGuardApplies = term.notBeforeOnlyAfter == null ||
                prev == null || !prev.isLetter() || prev in term.notBeforeOnlyAfter
            val skip = (prev != null && prev in term.notAfterChars) ||
                (beforeGuardApplies && term.notBefore.any { text.startsWith(it, end) }) ||
                (term.nameBefore && (prev == null || !prev.isNameChar()))
            sb.append(text, from, at)
            sb.append(if (skip) term.src else tag)
            from = end
        }
        sb.append(text, from, text.length)
        return sb.toString()
    }

    /** Kanji or katakana: what a name in front of 君 is written in. */
    private fun Char.isNameChar(): Boolean =
        code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0x30A1..0x30FC

    /** Replace honorifics in [text] with their romanized forms, in place. */
    fun romanize(text: String, lang: String): String {
        val protected = protect(text, lang)
        return restore(protected.text, protected.restore)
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
