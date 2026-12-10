package eu.kanade.tachiyomi.core.translate.provider.llm

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File

internal object LlmSupport {

    private const val MIN_TOTAL_MEM_BYTES = 5_000_000_000L

    // A 12 GB phone reports about 11.6 GB.
    private const val MIN_REPACK_TOTAL_MEM_BYTES = 10_000_000_000L
    private const val ABI_ARM64 = "arm64-v8a"
    private const val ABI_X86_64 = "x86_64"
    private val ARM64_FEATURES = listOf("asimddp", "asimdhp")
    private val X86_64_FEATURES = listOf("avx2", "fma", "f16c", "bmi2")

    fun isSupported(context: Context): Boolean {
        if (!Process.is64Bit()) return false
        val manager = context.getSystemService(ActivityManager::class.java)!!
        val memoryInfo = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        if (memoryInfo.totalMem < MIN_TOTAL_MEM_BYTES) return false
        val abi = Build.SUPPORTED_64_BIT_ABIS.firstOrNull() ?: return false
        val cpuInfo = runCatching { File("/proc/cpuinfo").readText() }.getOrNull() ?: return false
        return hasRequiredCpuFeatures(abi, cpuInfo)
    }

    fun canRepackWeights(context: Context): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java)!!
        val memoryInfo = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        return memoryInfo.totalMem >= MIN_REPACK_TOTAL_MEM_BYTES
    }

    internal fun hasRequiredCpuFeatures(abi: String, cpuInfo: String): Boolean {
        val features = cpuInfo.lowercase().split(Regex("[^a-z0-9]+"))
        return when (abi) {
            ABI_ARM64 -> ARM64_FEATURES.all { features.contains(it) }
            ABI_X86_64 -> X86_64_FEATURES.all { features.contains(it) }
            else -> false
        }
    }
}
