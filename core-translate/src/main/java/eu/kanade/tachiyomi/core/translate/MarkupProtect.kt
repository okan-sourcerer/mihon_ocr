package eu.kanade.tachiyomi.core.translate

/**
 * Preserves links and inline markup through machine translation, using the same
 * "protect & restore" sentinel trick as [Honorifics]: each construct is swapped
 * for a single private-use codepoint before translating and swapped back after.
 *
 * A single codepoint is used (rather than a pseudo-word) because NMT either
 * copies it through verbatim or drops it whole — it never partially mangles it
 * the way a multi-character token gets mangled. See [Honorifics] for the history.
 *
 * Sentinels live at [SENTINEL_BASE] (U+E100), deliberately *above* the honorific
 * range (U+E000…U+E0FF) so the two protectors can nest without the honorific
 * restorer stripping link markers as stray sentinels.
 *
 * Markdown links and images are protected **whole**, label included. Translating
 * the label would mean reassembling `[label](url)` around model output that has
 * often moved or dropped the brackets; keeping the construct intact guarantees
 * the link still works, at the cost of leaving its label untranslated.
 */
object MarkupProtect {

    data class Protected(val text: String, val restore: Map<String, String>)

    /**
     * Order matters: images before links (an image *is* a bracketed link with a
     * leading `!`), and both before bare URLs, so a URL already inside a
     * markdown construct isn't protected twice.
     */
    private val PATTERNS: List<Regex> = listOf(
        Regex("""!\[[^\]]*]\([^)]*\)"""),
        Regex("""\[[^\]]*]\([^)]*\)"""),
        Regex("""<[a-zA-Z/][^>\n]{0,60}>"""),
        Regex("""(?:https?://|www\.)\S+"""),
    )

    /** Replace links/markup in [text] with sentinels; returns the sentinel→source map. */
    fun protect(text: String): Protected {
        if (text.isEmpty()) return Protected(text, emptyMap())
        val restore = LinkedHashMap<String, String>()
        var working = text
        for (pattern in PATTERNS) {
            working = pattern.replace(working) { match ->
                if (restore.size >= SENTINEL_COUNT) return@replace match.value
                val tag = tagFor(restore.size)
                restore[tag] = match.value
                tag
            }
        }
        return Protected(working, restore)
    }

    /**
     * Swap sentinels in [text] back to their original constructs. A sentinel the
     * model dropped means its link is lost from the output; it's appended at the
     * end rather than silently discarded, so no URL disappears entirely.
     */
    fun restore(text: String, restore: Map<String, String>): String {
        if (restore.isEmpty()) return text
        var out = text
        val dropped = ArrayList<String>()
        for ((tag, source) in restore) {
            if (out.contains(tag)) {
                out = out.replace(tag, source)
            } else {
                dropped += source
            }
        }
        // Strip any sentinel in our range the model garbled but didn't drop, so
        // the output never shows a leftover marker.
        out = out.filterNot { it.code in SENTINEL_BASE until SENTINEL_BASE + SENTINEL_COUNT }
        if (dropped.isNotEmpty()) {
            out = out.trimEnd() + dropped.joinToString(prefix = " ", separator = " ")
        }
        return out
    }

    /** True if [text] is nothing but sentinels/whitespace — no point translating it. */
    fun isOnlyProtected(text: String): Boolean = text.isNotEmpty() && text.all {
        it.isWhitespace() || it.code in SENTINEL_BASE until SENTINEL_BASE + SENTINEL_COUNT
    }

    private fun tagFor(i: Int): String = (SENTINEL_BASE + i).toChar().toString()

    private const val SENTINEL_BASE = 0xE100
    private const val SENTINEL_COUNT = 256
}
