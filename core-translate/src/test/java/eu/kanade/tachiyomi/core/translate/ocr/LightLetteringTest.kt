package eu.kanade.tachiyomi.core.translate.ocr

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class LightLetteringTest {

    @Test
    fun `bright block enclosed by a dark ring returns exactly the block`() {
        val mask =
            isolateLightLettering(
                lumaCrop(WIDTH, HEIGHT) { x, y ->
                    if (darkRing(x, y)) DARK else BRIGHT
                },
                WIDTH,
                HEIGHT,
            )
        mask shouldNotBe null
        mask!!.toList() shouldBe maskOf(WIDTH, HEIGHT) { x, y -> x in 3..6 && y in 3..6 }
    }

    @Test
    fun `dark bars on white with a small hole return null`() {
        val mask = isolateLightLettering(
            lumaCrop(WIDTH, HEIGHT) { x, y -> if (darkBar(x, y) && !smallHole(x, y)) DARK else BRIGHT },
            WIDTH,
            HEIGHT,
        )
        mask shouldBe null
    }

    @Test
    fun `bright glyph on a dark background returns the glyph`() {
        val mask =
            isolateLightLettering(lumaCrop(WIDTH, HEIGHT) { x, y -> if (glyph(x, y)) BRIGHT else DARK }, WIDTH, HEIGHT)
        mask shouldNotBe null
        mask!!.toList() shouldBe maskOf(WIDTH, HEIGHT) { x, y -> glyph(x, y) }
    }

    @Test
    fun `all-white crop returns null`() {
        isolateLightLettering(lumaCrop(WIDTH, HEIGHT) { _, _ -> BRIGHT }, WIDTH, HEIGHT) shouldBe null
    }

    @Test
    fun `all-dark crop returns null`() {
        isolateLightLettering(lumaCrop(WIDTH, HEIGHT) { _, _ -> DARK }, WIDTH, HEIGHT) shouldBe null
    }
}

private const val WIDTH = 10
private const val HEIGHT = 10
private const val BRIGHT = 220
private const val DARK = 20

private fun lumaCrop(width: Int, height: Int, fill: (x: Int, y: Int) -> Int): IntArray =
    IntArray(width * height) { i -> fill(i % width, i / height) }

private fun maskOf(width: Int, height: Int, glyph: (x: Int, y: Int) -> Boolean): List<Boolean> =
    List(width * height) { i -> glyph(i % width, i / height) }

private fun darkRing(x: Int, y: Int): Boolean = x in 2..7 && y in 2..7 && (x == 2 || x == 7 || y == 2 || y == 7)

private fun darkBar(x: Int, y: Int): Boolean = x in 1..8 && y in 1..8

private fun smallHole(x: Int, y: Int): Boolean = x in 4..5 && y in 4..5

private fun glyph(x: Int, y: Int): Boolean = x in 3..6 && y in 2..7
