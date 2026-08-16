package eu.kanade.tachiyomi.core.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class TextChunkerTest {

    private fun roundTrip(text: String, maxChars: Int = TextChunker.DEFAULT_MAX_CHARS) {
        TextChunker.split(text, maxChars).joinToString("") {
            when (it) {
                is TextChunker.Piece.Text -> it.value
                is TextChunker.Piece.Literal -> it.value
            }
        } shouldBe text
    }

    @Test
    fun `split is lossless for plain prose`() {
        roundTrip("これは説明です。とても面白い漫画です。")
    }

    @Test
    fun `split is lossless for markdown structure`() {
        roundTrip(
            """
            ## あらすじ

            - 第一巻の説明です。
            - 第二巻の説明です。

            > 引用文です。

            1. 番号付き
            2) 別の形式
            """.trimIndent(),
        )
    }

    @Test
    fun `split is lossless with blank and whitespace-only lines`() {
        roundTrip("最初の段落。\n\n   \n\n二番目の段落。")
    }

    @Test
    fun `split is lossless for empty and single newline`() {
        roundTrip("")
        roundTrip("\n")
        roundTrip("\n\n\n")
    }

    @Test
    fun `split is lossless when a sentence exceeds the limit`() {
        roundTrip("あ".repeat(50) + "。" + "い".repeat(120), maxChars = 40)
    }

    @Test
    fun `split is lossless for text with no sentence delimiters at all`() {
        roundTrip("あ".repeat(200), maxChars = 30)
    }

    @Test
    fun `text pieces respect the max length`() {
        val text = List(40) { "これは第${it}文です。" }.joinToString("")
        TextChunker.split(text, maxChars = 60)
            .filterIsInstance<TextChunker.Piece.Text>()
            .forEach { (it.value.length <= 60) shouldBe true }
    }

    @Test
    fun `markdown markers are kept out of translatable text`() {
        val pieces = TextChunker.split("## 見出し\n- 項目です。")
        val texts = pieces.filterIsInstance<TextChunker.Piece.Text>().map { it.value }
        texts shouldBe listOf("見出し", "項目です。")
    }

    @Test
    fun `translate preserves layout and only translates cjk`() = runTest {
        val source = "## あらすじ\n\nStaff credits here\n\n- 説明です。"
        val out = TextChunker.translate(source) { "X" }
        out shouldBe "## X\n\nStaff credits here\n\n- X"
    }

    @Test
    fun `translate leaves links intact`() = runTest {
        val source = "詳しくは https://example.com/a_b を見てください。"
        // A model that drops everything but still returns the sentinel.
        val out = TextChunker.translate(source) { chunk ->
            chunk.filter { it.code in 0xE100..0xE1FF }
        }
        out.contains("https://example.com/a_b") shouldBe true
    }

    @Test
    fun `translate restores a dropped link rather than losing it`() = runTest {
        val source = "参考: https://example.com/x です。"
        val out = TextChunker.translate(source) { "See reference." }
        out.contains("https://example.com/x") shouldBe true
    }

    @Test
    fun `already latin text is passed through untouched`() = runTest {
        val source = "Delicious in Dungeon is a fantasy manga."
        TextChunker.translate(source) { "SHOULD NOT BE CALLED" } shouldBe source
    }
}
