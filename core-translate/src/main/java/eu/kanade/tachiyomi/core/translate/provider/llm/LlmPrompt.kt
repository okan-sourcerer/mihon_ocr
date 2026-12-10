package eu.kanade.tachiyomi.core.translate.provider.llm

internal object LlmPrompt {

    private data class Language(val name: String, val code: String)

    private val languages = mapOf(
        "ko" to Language("Korean", "ko"),
        "ja" to Language("Japanese", "ja"),
        "zh" to Language("Chinese", "zh-Hans"),
        "en" to Language("English", "en"),
    )

    private val turnMarkers = listOf("<start_of_turn>", "<end_of_turn>")

    private val numberedLine = Regex("^(\\d+)[.)]\\s*(.*)$")

    fun page(texts: List<String>, source: String, target: String): String {
        val from = languages.getValue(source)
        val to = languages.getValue(target)
        val bubbles = texts.mapIndexed { index, text ->
            "${index + 1}. ${stripMarkers(text).replace("\n", " ")}"
        }
        return buildString {
            appendLine("<start_of_turn>user")
            appendLine(
                "You are a professional ${from.name} (${from.code}) to ${to.name} (${to.code}) translator.",
            )
            appendLine(
                "The text is numbered speech bubbles and captions from one page of a comic, in reading order. " +
                    "Translate it as natural comic dialogue: keep it short, " +
                    "keep the speaker's tone (rude stays rude, casual stays casual), " +
                    "keep romanized honorifics such as -san, sunbae or oppa as written, " +
                    "and keep the numbering. " +
                    "Produce only the ${to.name} translation, without any additional explanations or commentary. " +
                    "Please translate the following ${from.name} text into ${to.name}:",
            )
            appendLine()
            appendLine()
            append(bubbles.joinToString("\n"))
            appendLine("<end_of_turn>")
            appendLine("<start_of_turn>model")
        }
    }

    fun plain(text: String, source: String, target: String): String {
        val from = languages.getValue(source)
        val to = languages.getValue(target)
        return buildString {
            appendLine("<start_of_turn>user")
            appendLine(
                "You are a professional ${from.name} (${from.code}) to ${to.name} (${to.code}) translator. " +
                    "Your goal is to accurately convey the meaning and nuances of the original ${from.name} text " +
                    "while adhering to ${to.name} grammar, vocabulary, and cultural sensitivities.",
            )
            appendLine(
                "Produce only the ${to.name} translation, without any additional explanations or commentary. " +
                    "Please translate the following ${from.name} text into ${to.name}:",
            )
            appendLine()
            appendLine()
            append(stripMarkers(text))
            appendLine("<end_of_turn>")
            appendLine("<start_of_turn>model")
        }
    }

    fun parsePage(output: String, count: Int): List<String?> {
        val bubbles = MutableList<String?>(count) { null }
        // Continuations join the last accepted bubble; an ignored number detaches it.
        var lastAccepted = -1
        output.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) {
                return@forEach
            }
            val match = numberedLine.matchEntire(line)
            if (match != null) {
                val number = match.groupValues[1].toIntOrNull()
                val bubble = match.groupValues[2].ifBlank { null }
                if (number != null && number in 1..count && bubbles[number - 1] == null) {
                    bubbles[number - 1] = bubble
                    lastAccepted = if (bubble != null) number - 1 else -1
                } else {
                    lastAccepted = -1
                }
                return@forEach
            }
            if (lastAccepted >= 0) {
                bubbles[lastAccepted] = bubbles[lastAccepted] + " " + line
            }
        }
        return bubbles.map { bubble -> bubble?.let(::cleanBubble)?.takeIf { it.isNotBlank() } }
    }

    fun batches(texts: List<String>, maxChars: Int = 600): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var start = 0
        var total = 0
        texts.forEachIndexed { index, text ->
            if (index > start && total + text.length > maxChars) {
                ranges += start..(index - 1)
                start = index
                total = 0
            }
            total += text.length
        }
        if (texts.isNotEmpty()) {
            ranges += start..texts.lastIndex
        }
        return ranges
    }

    private fun stripMarkers(text: String): String =
        turnMarkers.fold(text) { stripped, marker -> stripped.replace(marker, "") }

    private fun cleanBubble(text: String): String {
        val trimmed = text.trim()
        if (trimmed.length >= 2) {
            val first = trimmed.first()
            val last = trimmed.last()
            if ((first == '"' && last == '"') || (first == '\u201C' && last == '\u201D')) {
                return trimmed.substring(1, trimmed.length - 1)
            }
        }
        return trimmed
    }
}
