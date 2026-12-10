package eu.kanade.tachiyomi.core.translate.provider.llm

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class LlmThreadsTest {

    @Test
    fun `all fast cores are capped at six`() {
        llmThreadCount(List(6) { 3628800 } + List(2) { 4608000 }, 8) shouldBe 6
    }

    @Test
    fun `cores below seventy percent of the highest are excluded`() {
        llmThreadCount(listOf(3000000) + List(3) { 2500000 } + List(4) { 1800000 }, 8) shouldBe 4
    }

    @Test
    fun `cores at seventy one percent count as fast`() {
        llmThreadCount(List(2) { 2800000 } + List(6) { 2000000 }, 8) shouldBe 6
    }

    @Test
    fun `only the fast cores are counted when the rest are slow`() {
        llmThreadCount(List(2) { 2800000 } + List(6) { 1800000 }, 8) shouldBe 2
    }

    @Test
    fun `an empty list with six cores falls back to three`() {
        llmThreadCount(emptyList(), 6) shouldBe 3
    }

    @Test
    fun `an empty list with eight cores falls back to four`() {
        llmThreadCount(emptyList(), 8) shouldBe 4
    }

    @Test
    fun `an empty list with two cores falls back to two`() {
        llmThreadCount(emptyList(), 2) shouldBe 2
    }
}
