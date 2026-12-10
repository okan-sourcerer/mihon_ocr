package eu.kanade.tachiyomi.core.translate.provider

import ai.onnxruntime.OrtEnvironment
import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import eu.kanade.tachiyomi.core.translate.ModelState
import eu.kanade.tachiyomi.core.translate.TranslationProvider
import eu.kanade.tachiyomi.core.translate.provider.opus.OpusInferenceEngine
import eu.kanade.tachiyomi.core.translate.provider.opus.OpusModelDownloader
import eu.kanade.tachiyomi.core.translate.provider.opus.OpusModelSpec
import eu.kanade.tachiyomi.core.translate.provider.opus.OpusModelStorage
import eu.kanade.tachiyomi.core.translate.provider.opus.OpusTokenizer
import eu.kanade.tachiyomi.core.translate.provider.opus.OpusVariant
import eu.kanade.tachiyomi.core.translate.tlog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * OPUS-MT real provider (Session 1 of Stage B).
 *
 * Currently implemented:
 *  - Per-pair model download from HuggingFace (Xenova mirrors, quantized)
 *  - Disk storage management with per-file size verification
 *  - Per-(source, target) [ModelState] StateFlow with download progress
 *
 * Not yet implemented:
 *  - ONNX Runtime inference (encoder + decoder loop)
 *  - SentencePiece tokenization
 *  - Actual [translate] returns the original text and logs a warning until
 *    Session 2 lands.
 *
 * The provider must be initialized with an Android [Context] via [bind]
 * before [ensureModel] or [translate] work. This is done from the app
 * module's startup path.
 */
class OpusMtTranslationProvider internal constructor(
    private val variant: OpusVariant = OpusVariant.FP32,
) : TranslationProvider {

    override val id: String = variant.id
    override val displayName: String = variant.displayName
    override val supportedSources: List<String> = OpusModelSpec.SUPPORTED.map { it.sourceLang }

    private data class Entry(
        val state: MutableStateFlow<ModelState>,
    )

    private val entries = mutableMapOf<Pair<String, String>, Entry>()
    private val mutex = Mutex()

    @SuppressLint("StaticFieldLeak")
    private var storage: OpusModelStorage? = null
    private var downloader: OpusModelDownloader? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Lazily-loaded inference engines, one per language pair. */
    private val engines = mutableMapOf<Pair<String, String>, OpusInferenceEngine>()
    private val engineMutex = Mutex()

    // One decode at a time: the engine pipeline translates a page's bubbles in
    // parallel, and concurrent runs on a ~400 MB FP32 session each allocate
    // their own working memory — enough to get the app killed on 3–4 GB devices.
    private val inferenceMutex = Mutex()
    private val ortEnv: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    /** Must be called once at app startup with an application context. */
    override fun bind(context: Context) {
        if (storage != null) return
        val appContext = context.applicationContext
        val s = OpusModelStorage(appContext, variant)
        storage = s
        downloader = OpusModelDownloader(s)
        // Seed each supported pair's state based on what's already on disk so
        // the model picker UI can show "Ready" without forcing a re-download.
        for (spec in OpusModelSpec.SUPPORTED) {
            val key = spec.sourceLang to spec.targetLang
            val initial = if (s.isPairComplete(spec)) ModelState.Ready else ModelState.NotInstalled
            entries[key] = Entry(MutableStateFlow(initial))
        }
    }

    override fun stateFor(source: String, target: String): StateFlow<ModelState> {
        val key = source to target
        return (
            entries[key] ?: run {
                // Unsupported pair — always NotInstalled.
                val s = MutableStateFlow<ModelState>(ModelState.NotInstalled)
                entries[key] = Entry(s)
                entries[key]!!
            }
            ).state.asStateFlow()
    }

    override suspend fun ensureModel(source: String, target: String) {
        val spec = OpusModelSpec.find(source, target)
            ?: error("OPUS-MT does not support $source→$target")
        val s = storage ?: error("OpusMtTranslationProvider not bound — call bind(context) first")
        val d = downloader ?: error("OpusMtTranslationProvider not bound")
        val key = source to target
        val entry = entries.getOrPut(key) { Entry(MutableStateFlow(ModelState.NotInstalled)) }

        if (entry.state.value is ModelState.Ready) return

        mutex.withLock {
            if (entry.state.value is ModelState.Ready) return@withLock
            if (s.isPairComplete(spec)) {
                entry.state.value = ModelState.Ready
                return@withLock
            }
            val progress = MutableStateFlow(-1f)
            entry.state.value = ModelState.Downloading(-1f)
            // Bridge inner progress flow → entry state so UI binders see updates.
            val bridge = progress
                .onEach { entry.state.value = ModelState.Downloading(it) }
                .launchIn(scope)
            try {
                d.download(spec, progress)
                entry.state.value = ModelState.Ready
            } catch (t: Throwable) {
                Log.w(TAG, "download failed for ${spec.pairKey}: ${t.message}")
                s.deletePair(spec)
                entry.state.value = ModelState.Failed(t)
                throw t
            } finally {
                bridge.cancel()
            }
        }
    }

    override suspend fun translate(text: String, source: String, target: String): String {
        if (text.isBlank()) return text
        val key = source to target
        val state = entries[key]?.state?.value
        if (state !is ModelState.Ready) {
            error("OPUS model for $source→$target is not ready (state=$state)")
        }
        val engine = getOrLoadEngine(source, target)
        return inferenceMutex.withLock {
            withContext(Dispatchers.Default) {
                engine.translate(text)
            }
        }
    }

    override suspend fun deleteModel(source: String, target: String) {
        val spec = OpusModelSpec.find(source, target) ?: return
        val s = storage ?: return
        val key = source to target
        // Evict any loaded inference engine first so we're not deleting files
        // out from under an open ONNX session.
        engineMutex.withLock {
            engines.remove(key)?.let { runCatching { it.close() } }
        }
        s.deletePair(spec)
        entries[key]?.state?.value = ModelState.NotInstalled
    }

    override suspend fun refreshInstalledState(target: String) {
        val s = storage ?: return
        for (spec in OpusModelSpec.SUPPORTED) {
            if (spec.targetLang != target) continue
            val key = spec.sourceLang to spec.targetLang
            val entry = entries.getOrPut(key) { Entry(MutableStateFlow(ModelState.NotInstalled)) }
            if (entry.state.value is ModelState.Downloading) continue
            entry.state.value = if (s.isPairComplete(spec)) ModelState.Ready else ModelState.NotInstalled
        }
    }

    override suspend fun storageBytes(): Long {
        val s = storage ?: return 0L
        return OpusModelSpec.SUPPORTED.sumOf { s.totalBytesOnDisk(it) }
    }

    override suspend fun clearAll() {
        OpusModelSpec.SUPPORTED.forEach { deleteModel(it.sourceLang, it.targetLang) }
    }

    private suspend fun getOrLoadEngine(source: String, target: String): OpusInferenceEngine {
        val key = source to target
        engines[key]?.let { return it }
        val spec = OpusModelSpec.find(source, target)
            ?: error("OPUS-MT does not support $source→$target")
        val s = storage ?: error("OpusMtTranslationProvider not bound")
        return engineMutex.withLock {
            engines[key] ?: run {
                tlog(TAG) { "loading inference engine for ${spec.pairKey}" }
                val tokenizer = OpusTokenizer.load(spec, s)
                val engine = OpusInferenceEngine.load(ortEnv, spec, s, tokenizer)
                engines[key] = engine
                engine
            }
        }
    }

    companion object {
        private const val TAG = "OpusMtProvider"
    }
}
