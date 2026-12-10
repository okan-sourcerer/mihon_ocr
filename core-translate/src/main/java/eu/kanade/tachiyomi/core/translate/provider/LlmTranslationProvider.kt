package eu.kanade.tachiyomi.core.translate.provider

import android.content.Context
import android.util.Log
import eu.kanade.tachiyomi.core.translate.ModelState
import eu.kanade.tachiyomi.core.translate.SeriesCharacter
import eu.kanade.tachiyomi.core.translate.TranslationProvider
import eu.kanade.tachiyomi.core.translate.provider.llm.LlmModel
import eu.kanade.tachiyomi.core.translate.provider.llm.LlmPrompt
import eu.kanade.tachiyomi.core.translate.provider.llm.LlmSession
import eu.kanade.tachiyomi.core.translate.provider.llm.LlmSupport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * TranslateGemma 4B through llama.cpp: one model serves every source language,
 * and every request translates a whole page of bubbles at once.
 */
internal class LlmTranslationProvider : TranslationProvider {

    override val id: String = PROVIDER_ID
    override val displayName: String = "TranslateGemma 4B"
    override val hasSharedModel: Boolean = true
    override val keepsRomanizedWords: Boolean = true
    override val usesCharacters: Boolean = true
    override val maxInputChars: Int = MAX_INPUT_CHARS

    // The download must outlive its caller: a 2.5 GB fetch cannot die with the settings screen.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    // Kept apart from [mutex], which is held for seconds while a page generates.
    private val downloadMutex = Mutex()
    private val sharedState = MutableStateFlow<ModelState>(ModelState.NotInstalled)
    private val unsupportedState: StateFlow<ModelState> = MutableStateFlow(ModelState.NotInstalled)

    private var model: LlmModel? = null
    private var availableSources: List<String> = emptyList()
    private var repackWeights = false
    private var download: Deferred<Unit>? = null
    private var session: LlmSession? = null

    override val supportedSources: List<String>
        get() = availableSources

    override val supportedTargets: List<String> = LlmPrompt.targets

    override fun bind(context: Context) {
        if (model != null) return
        val app = context.applicationContext
        val loaded = LlmModel(app)
        model = loaded
        availableSources = if (LlmSupport.isSupported(app)) SOURCES else emptyList()
        repackWeights = LlmSupport.canRepackWeights(app)
        sharedState.value = if (loaded.isComplete) ModelState.Ready else ModelState.NotInstalled
    }

    override fun stateFor(source: String, target: String): StateFlow<ModelState> =
        if (target in supportedTargets && source in availableSources) sharedState else unsupportedState

    override suspend fun ensureModel(source: String, target: String) {
        val pending = downloadMutex.withLock {
            if (sharedState.value is ModelState.Ready) {
                null
            } else {
                (download ?: scope.async { downloadModel() }).also { download = it }
            }
        } ?: return
        pending.await()
    }

    override suspend fun translate(text: String, source: String, target: String): String {
        check(sharedState.value is ModelState.Ready) { "TranslateGemma model is not installed" }
        return mutex.withLock {
            sessionFor().generate(LlmPrompt.plain(text, source, target), MAX_TOKENS).trim()
        }
    }

    override suspend fun translateAll(
        texts: List<String>,
        source: String,
        target: String,
        keepHonorifics: Boolean,
        characters: List<SeriesCharacter>,
    ): List<String> {
        if (texts.isEmpty()) return texts
        check(sharedState.value is ModelState.Ready) { "TranslateGemma model is not installed" }
        return mutex.withLock {
            val active = sessionFor()
            val bubbles = MutableList<String?>(texts.size) { null }
            LlmPrompt.batches(texts, maxInputChars).forEach { range ->
                val page = texts.subList(range.first, range.last + 1)
                generatePage(active, page, source, target, keepHonorifics, characters).forEachIndexed { index, bubble ->
                    if (bubble != null) {
                        bubbles[range.first + index] = bubble
                    }
                }
            }
            bubbles.forEachIndexed { index, bubble ->
                if (bubble != null) return@forEachIndexed
                bubbles[index] = generatePage(
                    active,
                    listOf(texts[index]),
                    source,
                    target,
                    keepHonorifics,
                    characters,
                ).firstOrNull()
            }
            bubbles.mapIndexed { index, bubble -> bubble ?: texts[index] }
        }
    }

    // One model serves every target, so the pair is irrelevant here.
    override suspend fun deleteModel(source: String, target: String) = removeModel()

    override suspend fun clearAll() = removeModel()

    override suspend fun refreshInstalledState(target: String) {
        if (sharedState.value is ModelState.Downloading) return
        sharedState.value = if (model?.isComplete == true) ModelState.Ready else ModelState.NotInstalled
    }

    override suspend fun storageBytes(): Long = model?.bytesOnDisk ?: 0L

    private suspend fun downloadModel() {
        try {
            sharedState.value = ModelState.Downloading(0f)
            requireNotNull(model).download { progress ->
                sharedState.value = ModelState.Downloading(progress)
            }
            sharedState.value = ModelState.Ready
        } catch (error: CancellationException) {
            sharedState.value = ModelState.NotInstalled
            throw error
        } catch (error: Throwable) {
            sharedState.value = ModelState.Failed(error)
            throw error
        } finally {
            downloadMutex.withLock {
                download = null
            }
        }
    }

    private suspend fun removeModel() {
        val pending = downloadMutex.withLock { download?.also { download = null } }
        pending?.cancelAndJoin()
        mutex.withLock {
            session?.close()
            session = null
            model?.delete()
        }
        sharedState.value = ModelState.NotInstalled
    }

    private suspend fun sessionFor(): LlmSession {
        session?.let { return it }
        val file = requireNotNull(model).file
        return withContext(Dispatchers.IO) {
            LlmSession.load(file, repackWeights).also { session = it }
        }
    }

    private suspend fun generatePage(
        active: LlmSession,
        texts: List<String>,
        source: String,
        target: String,
        keepHonorifics: Boolean,
        characters: List<SeriesCharacter>,
    ): List<String?> {
        val output = try {
            active.generate(LlmPrompt.page(texts, source, target, keepHonorifics, characters), MAX_TOKENS)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IllegalStateException) {
            Log.w(TAG, "Generation failed", error)
            null
        } ?: return List(texts.size) { null }
        return LlmPrompt.parsePage(output, texts.size)
    }

    private companion object {
        const val TAG = "LlmTranslationProvider"
        const val PROVIDER_ID = "translategemma"
        const val MAX_TOKENS = 900
        const val MAX_INPUT_CHARS = 600
        val SOURCES = listOf("ja", "ko", "zh")
    }
}
