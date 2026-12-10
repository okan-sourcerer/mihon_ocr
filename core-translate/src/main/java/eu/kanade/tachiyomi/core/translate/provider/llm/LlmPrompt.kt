package eu.kanade.tachiyomi.core.translate.provider.llm

import eu.kanade.tachiyomi.core.translate.GenreTerms
import eu.kanade.tachiyomi.core.translate.SeriesCharacter

internal object LlmPrompt {

    private data class Language(val name: String, val code: String)

    private val languages = mapOf(
        "ko" to Language("Korean", "ko"),
        "ja" to Language("Japanese", "ja"),
        "zh" to Language("Chinese", "zh-Hans"),
        "en" to Language("English", "en"),
        "ar" to Language("Arabic", "ar"),
        "bg" to Language("Bulgarian", "bg"),
        "bn" to Language("Bengali", "bn"),
        "ca" to Language("Catalan", "ca"),
        "cs" to Language("Czech", "cs"),
        "da" to Language("Danish", "da"),
        "de" to Language("German", "de"),
        "el" to Language("Greek", "el"),
        "es" to Language("Spanish", "es"),
        "et" to Language("Estonian", "et"),
        "fa" to Language("Persian", "fa"),
        "fi" to Language("Finnish", "fi"),
        "tl" to Language("Filipino", "fil"),
        "fr" to Language("French", "fr"),
        "gu" to Language("Gujarati", "gu"),
        "he" to Language("Hebrew", "he"),
        "hi" to Language("Hindi", "hi"),
        "hr" to Language("Croatian", "hr"),
        "hu" to Language("Hungarian", "hu"),
        "id" to Language("Indonesian", "id"),
        "is" to Language("Icelandic", "is"),
        "it" to Language("Italian", "it"),
        "kn" to Language("Kannada", "kn"),
        "lt" to Language("Lithuanian", "lt"),
        "lv" to Language("Latvian", "lv"),
        "ml" to Language("Malayalam", "ml"),
        "mr" to Language("Marathi", "mr"),
        "nl" to Language("Dutch", "nl"),
        "no" to Language("Norwegian", "no"),
        "pa" to Language("Punjabi", "pa"),
        "pl" to Language("Polish", "pl"),
        "pt" to Language("Portuguese", "pt"),
        "ro" to Language("Romanian", "ro"),
        "ru" to Language("Russian", "ru"),
        "sk" to Language("Slovak", "sk"),
        "sl" to Language("Slovenian", "sl"),
        "sr" to Language("Serbian", "sr"),
        "sv" to Language("Swedish", "sv"),
        "sw" to Language("Swahili", "sw"),
        "ta" to Language("Tamil", "ta"),
        "te" to Language("Telugu", "te"),
        "th" to Language("Thai", "th"),
        "tr" to Language("Turkish", "tr"),
        "uk" to Language("Ukrainian", "uk"),
        "ur" to Language("Urdu", "ur"),
        "vi" to Language("Vietnamese", "vi"),
        "zu" to Language("Zulu", "zu"),
    )

    val targets: List<String> = languages.keys.toList()

    // Examples of another language end up in the translation, so each source gets its own.
    private val honorificExamples = mapOf(
        "ko" to "-ssi, sunbae or oppa",
        "ja" to "-san, -kun or senpai",
        "zh" to "shixiong or gege",
    )

    private val turnMarkers = listOf("<start_of_turn>", "<end_of_turn>")

    private val numberedLine = Regex("^(\\d+)[.)]\\s*(.*)$")

    private val latinRun = Regex("-?[A-Za-z][A-Za-z'-]*(?: -?[A-Za-z][A-Za-z'-]*)*")

    private fun latinRuns(texts: List<String>): List<String> =
        texts.flatMap { latinRun.findAll(it) }
            .map { it.value }
            .filter { run -> run.count { char -> char.isLetter() } >= 2 }
            .distinct()

    fun page(
        texts: List<String>,
        source: String,
        target: String,
        keepHonorifics: Boolean,
        characters: List<SeriesCharacter> = emptyList(),
    ): LlmRequest {
        val from = languages.getValue(source)
        val to = languages.getValue(target)
        val bubbles = texts.mapIndexed { index, text ->
            "${index + 1}. ${stripMarkers(text).replace("\n", " ")}"
        }
        val copyWords = latinRuns(texts.map(::stripMarkers))
            .filter { target == "en" || !GenreTerms.isEnglishName(it) }
        val copyInstruction = if (copyWords.isEmpty()) {
            ""
        } else {
            "Copy these words exactly: ${copyWords.joinToString(", ")}. "
        }
        val characterInstruction = if (characters.isEmpty()) {
            ""
        } else {
            val sentences = characters.take(SeriesCharacter.MAX_PER_SERIES).joinToString(" ") { character ->
                val name = stripMarkers(character.name).replace("\n", " ")
                val gender = if (character.isFemale) "a woman (she/her)" else "a man (he/him)"
                "$name is $gender."
            }
            " Use the right pronouns for these characters: $sentences"
        }
        val honorificInstruction = if (keepHonorifics) {
            "keep romanized honorifics such as ${honorificExamples.getValue(source)} as written, "
        } else {
            ""
        }
        val instructions = buildString {
            appendLine("<start_of_turn>user")
            appendLine(
                "You are a professional ${from.name} (${from.code}) to ${to.name} (${to.code}) translator.",
            )
            append(
                "The text is numbered speech bubbles and captions from one page of a comic, in reading order. " +
                    "Translate it as natural comic dialogue: keep it short, " +
                    "keep the speaker's tone (rude stays rude, casual stays casual), " +
                    honorificInstruction +
                    "and keep the numbering.$characterInstruction",
            )
        }
        // The copy list before the output instruction kept 15 of 17 genre terms.
        val text = buildString {
            append(" $copyInstruction")
            append("Produce only the ${to.name} translation, without any additional explanations or commentary. ")
            appendLine("Please translate the following ${from.name} text into ${to.name}:")
            appendLine()
            appendLine()
            append(bubbles.joinToString("\n"))
            appendLine("<end_of_turn>")
            appendLine("<start_of_turn>model")
        }
        return LlmRequest(instructions, text)
    }

    fun plain(text: String, source: String, target: String): LlmRequest {
        val from = languages.getValue(source)
        val to = languages.getValue(target)
        val instructions = buildString {
            appendLine("<start_of_turn>user")
            appendLine(
                "You are a professional ${from.name} (${from.code}) to ${to.name} (${to.code}) translator. " +
                    "Your goal is to accurately convey the meaning and nuances of the original ${from.name} text " +
                    "while adhering to ${to.name} grammar, vocabulary, and cultural sensitivities.",
            )
            append(
                "Produce only the ${to.name} translation, without any additional explanations or commentary.",
            )
        }
        val promptText = buildString {
            appendLine(" Please translate the following ${from.name} text into ${to.name}:")
            appendLine()
            appendLine()
            append(stripMarkers(text))
            appendLine("<end_of_turn>")
            appendLine("<start_of_turn>model")
        }
        return LlmRequest(instructions, promptText)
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
