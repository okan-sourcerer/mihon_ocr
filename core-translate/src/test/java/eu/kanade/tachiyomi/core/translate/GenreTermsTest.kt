package eu.kanade.tachiyomi.core.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class GenreTermsTest {

    @Test
    fun `turns a Korean title with an honorific into a Lord form`() {
        GenreTerms.apply("검마님", "ko") shouldBe "Lord Sword Demon"
    }

    @Test
    fun `replaces the longest key first`() {
        GenreTerms.apply("천마신교", "ko") shouldBe "Heavenly Demon Cult"
    }

    @Test
    fun `keeps a Korean particle glued to the replacement`() {
        GenreTerms.apply("강호를", "ko") shouldBe "Gangho를"
    }

    @Test
    fun `separates adjacent Chinese terms with a space`() {
        GenreTerms.apply("师兄江湖", "zh") shouldBe "shixiong Jianghu"
    }

    @Test
    fun `maps traditional and simplified forms to the same name`() {
        GenreTerms.apply("靈氣", "zh") shouldBe "spiritual qi"
        GenreTerms.apply("灵气", "zh") shouldBe "spiritual qi"
    }

    @Test
    fun `does not split a longer term into a shorter one`() {
        GenreTerms.apply("마도사", "ko") shouldBe "mage"
    }

    @Test
    fun `leaves text without known terms untouched`() {
        GenreTerms.apply("hello world", "en") shouldBe "hello world"
    }
}
