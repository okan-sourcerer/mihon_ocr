package eu.kanade.tachiyomi.core.translate.ocr

import ai.onnxruntime.OrtEnvironment
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import eu.kanade.tachiyomi.core.translate.ModelState
import eu.kanade.tachiyomi.core.translate.ocr.paddle.PaddleGroup
import eu.kanade.tachiyomi.core.translate.ocr.paddle.PaddleModelDownloader
import eu.kanade.tachiyomi.core.translate.ocr.paddle.PaddleModelSpec
import eu.kanade.tachiyomi.core.translate.ocr.paddle.PaddleModelStorage
import eu.kanade.tachiyomi.core.translate.ocr.paddle.PaddleRecognizerSession
import eu.kanade.tachiyomi.core.translate.tlog
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

/**
 * PaddleOCR (PP-OCRv5) recognizer: per-language ONNX rec models with their own
 * character dictionary + CTC decode. A stronger reader than ML Kit for the
 * lines ML Kit's recognizer can't read; pair it with a detector that supplies
 * line-level crops ([CtdOcrEngine] using CTD's `lines_map`).
 *
 * Models download per language but share by group: `ja` and `zh` use the same
 * CJK model (downloading either satisfies both); `ko` is separate. Until a
 * language's model is installed, [recognize] returns "" (no read) — the
 * settings screen drives the download.
 */
internal class PaddleRecognizer : TextRecognizer {

    override val id: String = ID
    override val displayName: String = "PaddleOCR"
    override val autoDownloads: Boolean = false
    override val supportedLangs: List<String> = PaddleModelSpec.SUPPORTED_LANGS

    @SuppressLint("StaticFieldLeak")
    private var storage: PaddleModelStorage? = null
    private var downloader: PaddleModelDownloader? = null

    private val ortEnv: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    /** One state flow + lazily-loaded session per model group. */
    private val groupStates: Map<PaddleGroup, MutableStateFlow<ModelState>> =
        PaddleModelSpec.GROUPS.associateWith { MutableStateFlow<ModelState>(ModelState.NotInstalled) }
    private val sessions = mutableMapOf<PaddleGroup, PaddleRecognizerSession>()
    private val loadMutex = Mutex()
    private val downloadMutex = Mutex()

    override fun bind(context: Context) {
        if (storage != null) return
        val s = PaddleModelStorage(context.applicationContext)
        storage = s
        downloader = PaddleModelDownloader(s)
        groupStates.forEach { (group, state) ->
            state.value = if (s.isInstalled(group)) ModelState.Ready else ModelState.NotInstalled
        }
    }

    override fun stateFor(lang: String): StateFlow<ModelState> {
        val group = PaddleModelSpec.groupFor(lang) ?: return OcrEngine.ALWAYS_READY
        return groupStates.getValue(group).asStateFlow()
    }

    override fun isReady(lang: String): Boolean {
        val group = PaddleModelSpec.groupFor(lang) ?: return false
        return storage?.isInstalled(group) == true
    }

    override suspend fun ensureModel(lang: String) {
        val group = PaddleModelSpec.groupFor(lang) ?: return
        val s = storage ?: error("PaddleRecognizer not bound — call bind(context) first")
        val d = downloader ?: error("PaddleRecognizer not bound")
        val state = groupStates.getValue(group)
        if (state.value is ModelState.Ready) return
        downloadMutex.withLock {
            if (state.value is ModelState.Ready || s.isInstalled(group)) {
                state.value = ModelState.Ready
                return@withLock
            }
            state.value = ModelState.Downloading(-1f)
            try {
                val progress = MutableStateFlow(-1f)
                coroutineScope {
                    val job = launch { progress.collect { state.value = ModelState.Downloading(it) } }
                    d.download(group, progress)
                    job.cancel()
                }
                state.value = ModelState.Ready
            } catch (t: Throwable) {
                tlog(TAG) { "Paddle download failed for ${group.dirName}: ${t.message}" }
                s.delete(group)
                state.value = ModelState.Failed(t)
                throw t
            }
        }
    }

    override suspend fun deleteModel(lang: String) {
        val group = PaddleModelSpec.groupFor(lang) ?: return
        loadMutex.withLock {
            sessions.remove(group)?.let { runCatching { it.close() } }
        }
        storage?.delete(group)
        groupStates.getValue(group).value = ModelState.NotInstalled
    }

    override suspend fun refreshInstalledState() {
        val s = storage ?: return
        groupStates.forEach { (group, state) ->
            if (state.value is ModelState.Downloading) return@forEach
            state.value = if (s.isInstalled(group)) ModelState.Ready else ModelState.NotInstalled
        }
    }

    override suspend fun storageBytes(): Long = storage?.totalBytesOnDisk() ?: 0L

    override suspend fun clearAll() {
        loadMutex.withLock {
            sessions.values.forEach { runCatching { it.close() } }
            sessions.clear()
        }
        val s = storage ?: return
        PaddleModelSpec.GROUPS.forEach {
            s.delete(it)
            groupStates.getValue(it).value = ModelState.NotInstalled
        }
    }

    override suspend fun recognize(crop: Bitmap, lang: String): String {
        val session = sessionFor(lang) ?: return ""
        val vertical = crop.height > crop.width * VERTICAL_RATIO
        return withContext(Dispatchers.Default) {
            runCatching { session.recognize(crop, vertical) }
                .onFailure { tlog(TAG) { "recognize failed: ${it.message}" } }
                .getOrDefault("")
        }
    }

    private suspend fun sessionFor(lang: String): PaddleRecognizerSession? {
        val group = PaddleModelSpec.groupFor(lang) ?: return null
        val s = storage ?: return null
        if (!s.isInstalled(group)) return null
        sessions[group]?.let { return it }
        return loadMutex.withLock {
            sessions[group] ?: runCatching {
                PaddleRecognizerSession.load(
                    ortEnv,
                    s.recFile(group).absolutePath,
                    s.dictFile(group).absolutePath,
                )
            }
                .onFailure { tlog(TAG) { "Paddle load failed for ${group.dirName}: ${it.message}" } }
                .getOrNull()
                ?.also { sessions[group] = it }
        }
    }

    companion object {
        const val ID = "paddle"
        private const val TAG = "PaddleRec"

        // A crop taller than this ×width reads as vertical CJK; rotate it upright.
        private const val VERTICAL_RATIO = 1.2f
    }
}
