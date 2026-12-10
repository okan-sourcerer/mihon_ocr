package eu.kanade.tachiyomi.core.translate

import eu.kanade.tachiyomi.core.translate.provider.llm.LlmPrompt
import eu.kanade.tachiyomi.core.translate.provider.llm.LlmRequest
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class LlmPromptTest {

    @Test
    fun `parses numbered bubbles in order`() {
        LlmPrompt.parsePage("1. first\n2. second\n3. third", 3) shouldBe listOf("first", "second", "third")
    }

    @Test
    fun `keeps the first occurrence of a repeated number`() {
        LlmPrompt.parsePage("1. first\n1. second\n2. third", 2) shouldBe listOf("first", "third")
    }

    @Test
    fun `continues the previous bubble with an unnumbered line`() {
        LlmPrompt.parsePage("1. first\ncontinued\n2. second", 2) shouldBe listOf("first continued", "second")
    }

    @Test
    fun `removes one pair of wrapping quotes`() {
        LlmPrompt.parsePage("1. \"hello\"\n2. \u201Cworld\u201D", 2) shouldBe listOf("hello", "world")
    }

    @Test
    fun `ignores a number outside the page range`() {
        LlmPrompt.parsePage("1. first\n9. ignored", 1) shouldBe listOf("first")
    }

    @Test
    fun `keeps a number that appears mid line`() {
        LlmPrompt.parsePage("1. He said 2. things\n2. ok", 2) shouldBe listOf("He said 2. things", "ok")
    }

    @Test
    fun `returns null for a missing bubble`() {
        LlmPrompt.parsePage("1. first\n3. third", 3) shouldBe listOf("first", null, "third")
    }

    @Test
    fun `returns null for a blank bubble`() {
        LlmPrompt.parsePage("1. first\n2.\n3. third", 3) shouldBe listOf("first", null, "third")
    }

    @Test
    fun `continues the last accepted bubble, not the highest index`() {
        LlmPrompt.parsePage("2. second\n1. first\ncontinued", 2) shouldBe listOf("first continued", "second")
    }

    @Test
    fun `ignores continuations after an out of range number`() {
        LlmPrompt.parsePage("1. first\n9. ignored\ncontinued", 1) shouldBe listOf("first")
    }

    @Test
    fun `ignores continuations after a repeated number`() {
        LlmPrompt.parsePage("1. first\n1. second\ncontinued", 1) shouldBe listOf("first")
    }

    @Test
    fun `splits texts into ranges within the character limit`() {
        LlmPrompt.batches(listOf("aaa", "bbb", "ccc"), 6) shouldBe listOf(0..1, 2..2)
    }

    @Test
    fun `gives an oversized text its own range`() {
        LlmPrompt.batches(listOf("a".repeat(10), "bb"), 5) shouldBe listOf(0..0, 1..1)
    }

    @Test
    fun `returns no ranges for an empty list`() {
        LlmPrompt.batches(emptyList<String>()) shouldBe emptyList()
    }

    @Test
    fun `strips turn markers from page text`() {
        LlmPrompt.page(listOf("<start_of_turn>hi"), "ko", "en", keepHonorifics = true).prompt() shouldContain
            "1. hi<end_of_turn>"
    }

    @Test
    fun `strips turn markers from plain text`() {
        LlmPrompt.plain("<end_of_turn>hi", "ko", "en").prompt() shouldContain "hi<end_of_turn>"
    }

    @Test
    fun `lists the Latin words to copy in the text`() {
        LlmPrompt.page(listOf("Gangho", "Murim Alliance", "-nim"), "ko", "en", keepHonorifics = true)
            .prompt() shouldContain "Copy these words exactly: Gangho, Murim Alliance, -nim."
    }

    @Test
    fun `puts the copy list before the output instruction`() {
        LlmPrompt.page(listOf("Gangho"), "ko", "en", keepHonorifics = true).prompt() shouldContain
            "Copy these words exactly: Gangho. Produce only the English translation"
    }

    @Test
    fun `omits the copy list when no Latin word appears`() {
        LlmPrompt.page(listOf("강호에서"), "ko", "en", keepHonorifics = true).prompt() shouldNotContain
            "Copy these words exactly"
    }

    @Test
    fun `lists each Latin word once in order of appearance`() {
        LlmPrompt.page(listOf("Gangho", "Gangho", "Murim"), "ko", "en", keepHonorifics = true).prompt() shouldContain
            "Copy these words exactly: Gangho, Murim."
    }

    @Test
    fun `ignores a single stray Latin letter`() {
        LlmPrompt.page(listOf("a", "Gangho"), "ko", "en", keepHonorifics = true).prompt() shouldContain
            "Copy these words exactly: Gangho."
    }

    @Test
    fun `names the target language by its table entry`() {
        LlmPrompt.page(listOf("hi"), "ko", "tr", keepHonorifics = true).prompt() shouldContain "Turkish (tr)"
    }

    @Test
    fun `drops English names from the copy list for other targets`() {
        LlmPrompt.page(listOf("Fist King", "Gangho"), "ko", "tr", keepHonorifics = true).prompt() shouldContain
            "Copy these words exactly: Gangho."
    }

    @Test
    fun `keeps English names in the copy list for English targets`() {
        LlmPrompt.page(listOf("Fist King", "Gangho"), "ko", "en", keepHonorifics = true).prompt() shouldContain
            "Copy these words exactly: Fist King, Gangho."
    }

    @Test
    fun `names the pronouns for each character`() {
        LlmPrompt.page(
            listOf("hi"),
            "ko",
            "en",
            keepHonorifics = true,
            characters = listOf(SeriesCharacter("Gongsun Myeong", true), SeriesCharacter("Danwoo Seong", false)),
        ).prompt() shouldContain
            "Use the right pronouns for these characters: Gongsun Myeong is a woman (she/her). " +
            "Danwoo Seong is a man (he/him). "
    }

    @Test
    fun `omits the pronoun instruction without characters`() {
        LlmPrompt.page(listOf("강호에서"), "ko", "en", keepHonorifics = true).prompt() shouldNotContain
            "Use the right pronouns"
    }

    @Test
    fun `uses at most twenty characters`() {
        val characters = (1..25).map { SeriesCharacter("Person$it", it % 2 == 0) }
        val prompt = LlmPrompt.page(listOf("hi"), "ko", "en", keepHonorifics = true, characters = characters).prompt()
        prompt shouldContain "Person20 is a woman (she/her)."
        prompt shouldNotContain "Person21 is"
    }

    @Test
    fun `strips turn markers and newlines from a character name`() {
        LlmPrompt.page(
            listOf("hi"),
            "ko",
            "en",
            keepHonorifics = true,
            characters = listOf(SeriesCharacter("<start_of_turn>Anna\nLee", true)),
        ).prompt() shouldContain "Anna Lee is a woman (she/her)."
    }

    @Test
    fun `keeps the instructions identical for pages with different bubbles and copy words`() {
        val first = LlmPrompt.page(listOf("Gangho", "hello"), "ko", "en", keepHonorifics = true)
        val second = LlmPrompt.page(listOf("Murim Alliance", "bye"), "ko", "en", keepHonorifics = true)
        first.instructions shouldBe second.instructions
    }

    @Test
    fun `wraps the request in a user turn`() {
        val prompt = LlmPrompt.page(listOf("hi"), "ko", "en", keepHonorifics = true).prompt()
        prompt shouldStartWith "<start_of_turn>user\n"
        prompt shouldEndWith "<start_of_turn>model\n"
    }

    @Test
    fun `ends the instructions without a space`() {
        LlmPrompt.page(listOf("hi"), "ko", "en", keepHonorifics = true).instructions.endsWith(" ") shouldBe false
        LlmPrompt.plain("hi", "ko", "en").instructions.endsWith(" ") shouldBe false
    }

    @Test
    fun `separates the page bubbles from the instruction with two blank lines`() {
        LlmPrompt.page(listOf("hello"), "ko", "en", keepHonorifics = true).prompt() shouldContain
            "into English:\n\n\n1. hello"
    }

    @Test
    fun `separates the plain text from the instruction with two blank lines`() {
        LlmPrompt.plain("hello", "ko", "en").prompt() shouldContain "into English:\n\n\nhello"
    }

    @Test
    fun `uses Korean honorific examples and not Japanese ones`() {
        val prompt = LlmPrompt.page(listOf("hi"), "ko", "en", keepHonorifics = true).prompt()
        prompt shouldContain "-ssi, sunbae or oppa"
        prompt shouldNotContain "-san"
    }

    @Test
    fun `uses Japanese honorific examples`() {
        LlmPrompt.page(listOf("hi"), "ja", "en", keepHonorifics = true).prompt() shouldContain
            "-san, -kun or senpai"
    }

    @Test
    fun `omits the honorific clause when keepHonorifics is false`() {
        listOf("ko", "ja", "zh").forEach { lang ->
            LlmPrompt.page(listOf("hi"), lang, "en", keepHonorifics = false).prompt() shouldNotContain "honorifics"
        }
    }

    private fun LlmRequest.prompt(): String = instructions + text
}
