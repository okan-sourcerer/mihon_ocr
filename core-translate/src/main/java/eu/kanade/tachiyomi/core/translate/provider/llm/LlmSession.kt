package eu.kanade.tachiyomi.core.translate.provider.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Holds one loaded model; calls must be serialized by the caller.
 */
internal class LlmSession private constructor(private val handle: Long) : Closeable {

    override fun close() {
        nativeFree(handle)
    }

    suspend fun generate(prompt: String, maxTokens: Int): String {
        nativeReset(handle)
        val cancelled = AtomicBoolean(false)
        // Armed after the reset so a cancellation can never be wiped by it.
        val cancelHook = Job(currentCoroutineContext()[Job])
        cancelHook.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                cancelled.set(true)
                nativeCancel(handle)
            }
        }
        val output = try {
            withContext(Dispatchers.Default) {
                nativeGenerate(handle, prompt.toByteArray(), maxTokens)
            }
        } finally {
            cancelHook.complete()
        }
        if (cancelled.get()) {
            throw CancellationException("Generation was cancelled")
        }
        return output?.toString(Charsets.UTF_8)
            ?: throw IllegalStateException("Native generation returned no output")
    }

    companion object {
        private const val CONTEXT_TOKENS = 2048

        fun load(model: File): LlmSession {
            System.loadLibrary("translate-llm")
            val handle = nativeLoad(model.absolutePath, CONTEXT_TOKENS, threadCount())
            check(handle != 0L) { "Failed to load model ${model.absolutePath}" }
            return LlmSession(handle)
        }

        private fun threadCount() = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

        @JvmStatic
        private external fun nativeLoad(path: String, contextTokens: Int, threads: Int): Long

        @JvmStatic
        private external fun nativeGenerate(handle: Long, prompt: ByteArray, maxTokens: Int): ByteArray?

        @JvmStatic
        private external fun nativeReset(handle: Long)

        @JvmStatic
        private external fun nativeCancel(handle: Long)

        @JvmStatic
        private external fun nativeFree(handle: Long)
    }
}
