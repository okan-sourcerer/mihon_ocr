package eu.kanade.tachiyomi.core.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class ReadingOrderTest {

    private data class Box(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int)

    private fun List<Box>.horizontal() =
        sortedInBands(across = { it.top..it.bottom }, along = { it.left }, bandsReversed = false).map { it.text }

    private fun List<Box>.vertical() =
        sortedInBands(across = { it.left..it.right }, along = { it.top }, bandsReversed = true).map { it.text }

    @Test
    fun `fragments of one line read left to right despite a higher right fragment`() {
        val lines = listOf(
            Box("웬 정체", left = 10, top = 102, right = 120, bottom = 140),
            Box("모를 놈들이", left = 130, top = 100, right = 260, bottom = 138),
            Box("무더기로 나오더니만,", left = 15, top = 150, right = 250, bottom = 188),
        )
        lines.horizontal() shouldBe listOf("웬 정체", "모를 놈들이", "무더기로 나오더니만,")
    }

    @Test
    fun `stacked lines read top to bottom`() {
        val lines = listOf(
            Box("second", left = 0, top = 50, right = 100, bottom = 90),
            Box("first", left = 40, top = 0, right = 80, bottom = 40),
        )
        lines.horizontal() shouldBe listOf("first", "second")
    }

    @Test
    fun `fragments of one column read top to bottom despite a further right lower fragment`() {
        val lines = listOf(
            Box("下", left = 202, top = 120, right = 240, bottom = 200),
            Box("上", left = 200, top = 10, right = 238, bottom = 110),
            Box("次", left = 150, top = 10, right = 188, bottom = 200),
        )
        lines.vertical() shouldBe listOf("上", "下", "次")
    }

    @Test
    fun `a block box spanning two columns stays after the column it overlaps`() {
        // CTD boxes from the synthetic test page: the last two columns came back as one block.
        val lines = listOf(
            Box("かい", left = 236, top = 611, right = 436, bottom = 812),
            Box("それで", left = 385, top = 639, right = 449, bottom = 787),
            Box("本当に", left = 455, top = 641, right = 508, bottom = 787),
        )
        lines.vertical() shouldBe listOf("本当に", "それで", "かい")
    }
}
