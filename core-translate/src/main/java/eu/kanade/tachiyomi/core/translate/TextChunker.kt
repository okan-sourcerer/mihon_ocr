package eu.kanade.tachiyomi.core.translate

/**
 * Splits long, lightly-structured text (a series description) into pieces small
 * enough to translate one at a time, without losing its layout.
 *
 * Series descriptions are markdown-ish: headings, list items, block quotes, and
 * paragraphs separated by blank lines. Two problems follow from that:
 *
 *  - **Length.** The reader translates short speech bubbles; a description runs
 *    hundreds to thousands of characters and will exceed the input limits of the
 *    ONNX-backed providers (OPUS/NLLB).
 *  - **Structure.** Feeding raw markdown through an NMT model mangles the markers
 *    themselves — a translated `## ` heading marker or `- ` bullet is worse than
 *    an untranslated one.
 *
 * So the text is decomposed into [Piece.Literal] (layout to pass through
 * untouched — newlines, heading/bullet/quote markers) and [Piece.Text] (prose to
 * translate). Concatenating every piece in order reproduces the input exactly,
 * which is what lets [translate] rebuild the description with its layout intact.
 */
object TextChunker {

    sealed interface Piece {
        /** Prose to be translated. */
        data class Text(val value: String) : Piece

        /** Layout that must survive verbatim. */
        data class Literal(val value: String) : Piece
    }

    /** Leading markdown markers whose prose follows on the same line. */
    private val LINE_MARKER = Regex("""^(\s*(?:#{1,6}|[-*+]|\d+[.)]|>)\s+)(.*)$""")

    /** Sentence-ending punctuation, ASCII plus CJK full-width forms. */
    private const val SENTENCE_ENDS = ".!?。！？…"

    /**
     * Decompose [text] into translatable and literal pieces, with no
     * [Piece.Text] longer than [maxChars].
     *
     * Concatenating the results yields [text] unchanged.
     */
    fun split(text: String, maxChars: Int = DEFAULT_MAX_CHARS): List<Piece> {
        if (text.isEmpty()) return emptyList()
        val pieces = ArrayList<Piece>()
        val lines = text.split("\n")
        lines.forEachIndexed { index, line ->
            if (index > 0) pieces += Piece.Literal("\n")
            if (line.isBlank()) {
                if (line.isNotEmpty()) pieces += Piece.Literal(line)
                return@forEachIndexed
            }
            val match = LINE_MARKER.matchEntire(line)
            val marker = match?.groupValues?.get(1)
            val body = match?.groupValues?.get(2) ?: line
            if (marker != null) pieces += Piece.Literal(marker)
            if (body.isEmpty()) return@forEachIndexed
            splitLongText(body, maxChars).forEach { pieces += Piece.Text(it) }
        }
        return pieces
    }

    /**
     * Translate [text] piece by piece via [translateChunk], preserving layout.
     *
     * Chunks that hold no translatable source script are passed through rather
     * than sent to the model — that keeps already-Latin fragments (staff credits,
     * volume numbers) from being re-rendered, and mirrors the reader's behaviour.
     */
    suspend fun translate(
        text: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
        translateChunk: suspend (String) -> String,
    ): String {
        val pieces = split(text, maxChars)
        val out = StringBuilder(text.length)
        for (piece in pieces) {
            when (piece) {
                is Piece.Literal -> out.append(piece.value)
                is Piece.Text -> out.append(translatePiece(piece.value, translateChunk))
            }
        }
        return out.toString()
    }

    private suspend fun translatePiece(
        value: String,
        translateChunk: suspend (String) -> String,
    ): String {
        if (!SourceScript.containsSourceScript(value)) return value
        // Keep leading/trailing whitespace out of the model's hands so spacing
        // between pieces survives regardless of what it returns.
        val leading = value.takeWhile { it.isWhitespace() }
        val trailing = value.takeLastWhile { it.isWhitespace() }
        val core = value.substring(leading.length, value.length - trailing.length)
        if (core.isEmpty()) return value

        val protected = MarkupProtect.protect(core)
        if (MarkupProtect.isOnlyProtected(protected.text)) return value
        val translated = translateChunk(protected.text)
        val restored = MarkupProtect.restore(translated, protected.restore)
        return leading + restored.ifBlank { core } + trailing
    }

    /**
     * Break [text] into ≤[maxChars] pieces on sentence boundaries, falling back
     * to a word boundary for a single sentence that is itself too long. Every
     * character is retained, so the pieces concatenate back to [text].
     */
    private fun splitLongText(text: String, maxChars: Int): List<String> {
        if (text.length <= maxChars) return listOf(text)
        val out = ArrayList<String>()
        val current = StringBuilder()
        for (sentence in splitSentences(text)) {
            when {
                current.isEmpty() && sentence.length > maxChars -> {
                    out += splitOnWords(sentence, maxChars)
                }
                current.length + sentence.length > maxChars -> {
                    out += current.toString()
                    current.setLength(0)
                    if (sentence.length > maxChars) {
                        out += splitOnWords(sentence, maxChars)
                    } else {
                        current.append(sentence)
                    }
                }
                else -> current.append(sentence)
            }
        }
        if (current.isNotEmpty()) out += current.toString()
        return out
    }

    /**
     * Split on sentence-ending punctuation, keeping the punctuation and the
     * whitespace that follows it attached to the sentence it closes.
     */
    private fun splitSentences(text: String): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            current.append(ch)
            i++
            if (ch !in SENTENCE_ENDS) continue
            // Absorb any run of closing punctuation and the following whitespace.
            while (i < text.length && text[i] in SENTENCE_ENDS) {
                current.append(text[i])
                i++
            }
            while (i < text.length && text[i].isWhitespace()) {
                current.append(text[i])
                i++
            }
            out += current.toString()
            current.setLength(0)
        }
        if (current.isNotEmpty()) out += current.toString()
        return out
    }

    /** Last-resort split of an over-long sentence, preferring word boundaries. */
    private fun splitOnWords(text: String, maxChars: Int): List<String> {
        val out = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            val end = (start + maxChars).coerceAtMost(text.length)
            if (end == text.length) {
                out += text.substring(start)
                break
            }
            val breakAt = text.lastIndexOf(' ', end).takeIf { it > start } ?: end
            out += text.substring(start, breakAt)
            start = breakAt
        }
        return out
    }

    /**
     * Conservative default: comfortably inside the input limits of the
     * ONNX-backed providers while still giving the model whole sentences.
     */
    const val DEFAULT_MAX_CHARS = 400
}
