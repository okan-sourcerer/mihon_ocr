package eu.kanade.tachiyomi.core.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class SourceTextTest {

    private fun protectedText(text: String, lang: String): String {
        val p = Honorifics.protect(text, lang)
        // Show sentinels as their romanized form so assertions stay readable.
        return p.restore.entries.fold(p.text) { acc, (tag, rom) -> acc.replace(tag, "[$rom]") }
    }

    @Test
    fun `japanese lines join without spaces`() {
        SourceScript.joinLines(listOf("本当に", "大丈夫？"), "ja") shouldBe "本当に大丈夫？"
    }

    @Test
    fun `ocr spaces between cjk glyphs are dropped but latin keeps its space`() {
        SourceScript.joinLines(listOf("こ れ は OK です", "THE", "END"), "ja") shouldBe "これはOKですTHE END"
    }

    @Test
    fun `korean lines join with a space`() {
        SourceScript.joinLines(listOf("정말 괜찮아", "?"), "ko") shouldBe "정말 괜찮아 ?"
    }

    @Test
    fun `real honorifics are still protected`() {
        protectedText("田中さん、ゆいちゃんと来た", "ja") shouldBe "田中[-san]、ゆい[-chan]と来た"
        protectedText("田中君！", "ja") shouldBe "田中[-kun]！"
        protectedText("민수형, 지수 씨", "ko") shouldBe "민수[hyung], 지수 [-ssi]"
    }

    @Test
    fun `everyday words are not mistaken for honorifics`() {
        protectedText("ちゃんと食べて", "ja") shouldBe "ちゃんと食べて"
        protectedText("たくさんある", "ja") shouldBe "たくさんある"
        protectedText("君は誰だ", "ja") shouldBe "君は誰だ"
        protectedText("彼氏の様子が変", "ja") shouldBe "彼氏の様子が変"
        protectedText("날씨가 좋다", "ko") shouldBe "날씨가 좋다"
        protectedText("인형의 형태", "ko") shouldBe "인형의 형태"
    }
}
