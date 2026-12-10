package eu.kanade.tachiyomi.core.translate.provider.llm

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class LlmSupportTest {

    @Test
    fun `arm64 with asimddp and asimdhp is supported`() {
        LlmSupport.hasRequiredCpuFeatures("arm64-v8a", ARM64_CPU_INFO) shouldBe true
    }

    @Test
    fun `arm64 without asimdhp is rejected`() {
        LlmSupport.hasRequiredCpuFeatures("arm64-v8a", ARM64_CPU_INFO.replace("asimdhp", "")) shouldBe false
    }

    @Test
    fun `arm64 without asimddp is rejected`() {
        LlmSupport.hasRequiredCpuFeatures("arm64-v8a", ARM64_CPU_INFO.replace("asimddp", "")) shouldBe false
    }

    @Test
    fun `x86_64 with avx2 fma f16c and bmi2 is supported`() {
        LlmSupport.hasRequiredCpuFeatures("x86_64", X86_64_CPU_INFO) shouldBe true
    }

    @Test
    fun `x86_64 without bmi2 is rejected`() {
        LlmSupport.hasRequiredCpuFeatures("x86_64", X86_64_CPU_INFO.replace("bmi2", "")) shouldBe false
    }

    @Test
    fun `x86_64 without f16c is rejected`() {
        LlmSupport.hasRequiredCpuFeatures("x86_64", X86_64_CPU_INFO.replace("f16c", "")) shouldBe false
    }

    @Test
    fun `fma4 does not satisfy the fma requirement`() {
        LlmSupport.hasRequiredCpuFeatures("x86_64", "flags : avx2 fma4 f16c bmi2") shouldBe false
    }

    @Test
    fun `avx512f does not satisfy the avx2 requirement`() {
        LlmSupport.hasRequiredCpuFeatures("x86_64", "flags : avx512f fma f16c bmi2") shouldBe false
    }

    @Test
    fun `32 bit abi is rejected`() {
        LlmSupport.hasRequiredCpuFeatures("armeabi-v7a", ARM64_CPU_INFO) shouldBe false
    }

    @Test
    fun `empty cpu info is rejected`() {
        LlmSupport.hasRequiredCpuFeatures("arm64-v8a", "") shouldBe false
    }

    private companion object {
        val ARM64_CPU_INFO = "processor : 0\n" +
            "BogoMIPS : 38.40\n" +
            "Features : fp asimd evtstrm aes pmull sha1 sha2 crc32 asimddp asimdhp asimdrdm jscvt\n"

        val X86_64_CPU_INFO = "processor : 0\n" +
            "flags : fpu vme de pse tsc msr avx avx2 fma3 fma sse4_1 sse4_2 f16c bmi1 bmi2 aes\n"
    }
}
