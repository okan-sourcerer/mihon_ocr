package eu.kanade.tachiyomi.core.translate.provider

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import eu.kanade.tachiyomi.core.translate.ModelState
import eu.kanade.tachiyomi.core.translate.TranslationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Default provider: Google ML Kit on-device translate.
 * Small models (~30 MB per pair), fast, lower quality.
 */
class MlKitTranslationProvider : TranslationProvider {

    override val id: String = ID
    override val displayName: String = "ML Kit (default)"
    override val supportedSources: List<String> = listOf("ja", "ko", "zh")
    override val supportedTargets: List<String> = TranslateLanguage.getAllLanguages()
    override val autoDownloads: Boolean = true

    /**
     * ML Kit translates a whole string in one pass with no output-token budget to
     * exhaust, so it doesn't need the conservative default. Keeping chunks large
     * leaves paragraphs intact, which matters for quality: a paragraph split into
     * small pieces is translated without the surrounding context and reads worse.
     */
    override val maxInputChars: Int = 1500

    private data class Entry(
        val translator: Translator,
        val state: MutableStateFlow<ModelState>,
    )

    private val entries = mutableMapOf<Pair<String, String>, Entry>()
    private val mutex = Mutex()

    override fun stateFor(source: String, target: String): StateFlow<ModelState> {
        // synchronous read — create the entry if absent so the UI can observe.
        val key = source to target
        val existing = entries[key]
        if (existing != null) return existing.state.asStateFlow()
        val state = MutableStateFlow<ModelState>(ModelState.NotInstalled)
        val translator = buildTranslator(source, target)
        entries[key] = Entry(translator, state)
        return state.asStateFlow()
    }

    override suspend fun ensureModel(source: String, target: String) {
        val entry = getOrCreateEntry(source, target)
        if (entry.state.value is ModelState.Ready) return

        entry.state.value = ModelState.Downloading(-1f)
        try {
            entry.translator.downloadModelIfNeededSuspend(DownloadConditions.Builder().build())
            entry.state.value = ModelState.Ready
        } catch (t: Throwable) {
            entry.state.value = ModelState.Failed(t)
            throw t
        }
    }

    override suspend fun translate(text: String, source: String, target: String): String {
        ensureModel(source, target)
        val entry = getOrCreateEntry(source, target)
        return entry.translator.translateSuspend(text)
    }

    override suspend fun deleteModel(source: String, target: String) {
        // ML Kit translate models are keyed by (non-English) language, not by
        // pair — English is bundled. Deleting the source-language model frees
        // the storage for every pair that uses it.
        val model = TranslateRemoteModel.Builder(source).build()
        RemoteModelManager.getInstance().deleteDownloadedModel(model).await()
        mutex.withLock {
            entries.filterKeys { it.first == source }.values.forEach { it.state.value = ModelState.NotInstalled }
        }
    }

    override suspend fun clearAll() {
        // ML Kit gives no per-model size, so storageBytes stays 0; we can still
        // delete the downloaded language models here. English is bundled and
        // cannot be deleted.
        val manager = RemoteModelManager.getInstance()
        manager.getDownloadedModels(TranslateRemoteModel::class.java)
            .await()
            .filter { it.language != "en" }
            .forEach { model -> runCatching { manager.deleteDownloadedModel(model).await() } }
        mutex.withLock {
            entries.values.forEach { it.state.value = ModelState.NotInstalled }
        }
    }

    override suspend fun refreshInstalledState(target: String) {
        val downloaded = RemoteModelManager.getInstance()
            .getDownloadedModels(TranslateRemoteModel::class.java)
            .await()
            .map { it.language }
            .toSet()
        for (source in supportedSources) {
            val entry = getOrCreateEntry(source, target)
            // Don't stomp on an in-flight download.
            if (entry.state.value is ModelState.Downloading) continue
            // English is built in; any other target needs its own model too.
            val ready = source in downloaded && (target == "en" || target in downloaded)
            entry.state.value = if (ready) ModelState.Ready else ModelState.NotInstalled
        }
    }

    private suspend fun getOrCreateEntry(source: String, target: String): Entry {
        val key = source to target
        return mutex.withLock {
            entries[key] ?: Entry(
                translator = buildTranslator(source, target),
                state = MutableStateFlow(ModelState.NotInstalled),
            ).also { entries[key] = it }
        }
    }

    private fun buildTranslator(source: String, target: String): Translator =
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(source)
                .setTargetLanguage(target)
                .build(),
        )

    private suspend fun Translator.translateSuspend(text: String): String =
        suspendCancellableCoroutine { cont ->
            translate(text)
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }

    private suspend fun Translator.downloadModelIfNeededSuspend(conditions: DownloadConditions) =
        suspendCancellableCoroutine { cont ->
            downloadModelIfNeeded(conditions)
                .addOnSuccessListener { cont.resume(Unit) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }

    private suspend fun <T> Task<T>.await(): T =
        suspendCancellableCoroutine { cont ->
            addOnSuccessListener { cont.resume(it) }
            addOnFailureListener { cont.resumeWithException(it) }
        }

    companion object {
        const val ID = "mlkit"
    }
}
