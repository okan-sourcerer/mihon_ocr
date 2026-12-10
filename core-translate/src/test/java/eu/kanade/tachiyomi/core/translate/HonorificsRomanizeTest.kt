package eu.kanade.tachiyomi.core.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class HonorificsRomanizeTest {

    @Test
    fun `Korean suffix honorific glues to the preceding name`() {
        Honorifics.romanize("민수 씨, 잠깐만요.", "ko") shouldBe "민수-ssi, 잠깐만요."
    }

    @Test
    fun `Korean standalone term stays a separate word`() {
        Honorifics.romanize("선배, 어제는 왜 안 왔어요?", "ko") shouldBe "sunbae, 어제는 왜 안 왔어요?"
    }

    @Test
    fun `Japanese suffix honorific glues to the preceding name`() {
        Honorifics.romanize("田中さん、おはよう。", "ja") shouldBe "田中-san、おはよう。"
    }

    @Test
    fun `Text without honorifics is unchanged`() {
        Honorifics.romanize("오늘은 날씨가 좋아요.", "ko") shouldBe "오늘은 날씨가 좋아요."
    }
}
