package eu.kanade.tachiyomi.core.translate.ocr

import ai.onnxruntime.OrtEnvironment
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import eu.kanade.tachiyomi.core.translate.ModelState
import eu.kanade.tachiyomi.core.translate.TranslationEngine
import eu.kanade.tachiyomi.core.translate.ocr.ctd.CtdDetector
import eu.kanade.tachiyomi.core.translate.ocr.ctd.CtdModelDownloader
import eu.kanade.tachiyomi.core.translate.ocr.ctd.CtdModelStorage
import eu.kanade.tachiyomi.core.translate.tlog
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * OCR engine that detects text regions with Comic Text Detector (manga-trained,
 * language-agnostic, high recall) and recognizes each region with the given
 * [TextRecognizer]. Detection finds the boxes; recognition reads them.
 *
 * Falls back to plain ML Kit detection+recognition whenever the CTD model isn't
 * installed (or fails to load), so selecting this engine never breaks
 * translation — it just doesn't add recall until the model is downloaded.
 */
internal class CtdOcrEngine : OcrEngine {

    override val id: String = ID
    override val displayName: String = "Comic Text Detector"
    override val hasModel: Boolean = true

    /** Auto source-language classification + model-absent fallback use ML Kit. */
    private val mlKit = MlKitOcrEngine()

    /** Bundled reader used when the selected recognizer's model isn't installed. */
    private val fallbackRecognizer = MlKitRecognizer()

    private val ortEnv: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    @SuppressLint("StaticFieldLeak")
    private var storage: CtdModelStorage? = null
    private var downloader: CtdModelDownloader? = null
    private val state = MutableStateFlow<ModelState>(ModelState.NotInstalled)

    private var detector: CtdDetector? = null
    private val loadMutex = Mutex()
    private val downloadMutex = Mutex()

    override fun bind(context: Context) {
        if (storage != null) return
        val s = CtdModelStorage(context.applicationContext)
        storage = s
        downloader = CtdModelDownloader(s)
        state.value = if (s.isInstalled()) ModelState.Ready else ModelState.NotInstalled
    }

    override fun stateFlow(): StateFlow<ModelState> = state.asStateFlow()

    override suspend fun storageBytes(): Long = storage?.bytesOnDisk() ?: 0L

    override suspend fun ensureModel() {
        val d = downloader ?: return
        val s = storage ?: return
        if (s.isInstalled()) {
            state.value = ModelState.Ready
            return
        }
        downloadMutex.withLock {
            if (s.isInstalled()) {
                state.value = ModelState.Ready
                return@withLock
            }
            state.value = ModelState.Downloading(-1f)
            try {
                val progress = MutableStateFlow(-1f)
                coroutineScope {
                    val job = launch { progress.collect { state.value = ModelState.Downloading(it) } }
                    d.download(progress)
                    job.cancel()
                }
                state.value = ModelState.Ready
            } catch (t: Throwable) {
                tlog(TAG) { "CTD download failed: ${t.message}" }
                s.delete()
                state.value = ModelState.Failed(t)
                throw t
            }
        }
    }

    override suspend fun deleteModel() {
        loadMutex.withLock {
            detector?.let { runCatching { it.close() } }
            detector = null
        }
        storage?.delete()
        state.value = ModelState.NotInstalled
    }

    override suspend fun recognize(bitmap: Bitmap, sourceLang: String?, recognizer: TextRecognizer): OcrResult? {
        val det = loadedDetectorOrNull()
            ?: return mlKit.recognize(bitmap, sourceLang, fallbackRecognizer) // model not ready → plain ML Kit

        // Resolve recognition language: pinned, or one ML Kit full-image pass to
        // classify script (CTD detection itself is language-agnostic).
        val lang = if (sourceLang != null && sourceLang != TranslationEngine.SOURCE_AUTO) {
            sourceLang
        } else {
            mlKit.recognize(bitmap, sourceLang, fallbackRecognizer)?.sourceLang ?: return null
        }

        val boxes = det.detect(bitmap)
        if (boxes.isEmpty()) return OcrResult(lang, emptyList())

        // If the selected recognizer can't serve this language (e.g. PaddleOCR
        // model not downloaded), read the crops with bundled ML Kit instead of
        // returning blank — the page still translates, just without the upgrade.
        val rec = if (recognizer.isReady(lang)) {
            recognizer
        } else {
            tlog(TAG) { "recognizer ${recognizer.id} not ready for '$lang' → ML Kit fallback" }
            TranslationEngine.reportRecognizerFallback(recognizer.id, lang)
            fallbackRecognizer
        }
        val lines = ArrayList<LineInfo>()
        for (box in boxes) {
            // Pad the region a little for recognizer context; the detected box
            // itself (unpadded) stays the line's box for clustering + masking.
            val left = (box.left - CROP_PADDING_PX).coerceIn(0, bitmap.width - 1)
            val top = (box.top - CROP_PADDING_PX).coerceIn(0, bitmap.height - 1)
            val right = (box.right + CROP_PADDING_PX).coerceIn(left + 1, bitmap.width)
            val bottom = (box.bottom + CROP_PADDING_PX).coerceIn(top + 1, bitmap.height)
            if (right - left < 2 || bottom - top < 2) continue
            val crop = runCatching { Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top) }
                .getOrNull() ?: continue

            val text = runCatching { rec.recognize(crop, lang) }.getOrNull().orEmpty()
            // A read cut short by cancellation comes back blank; don't take it for a block.
            currentCoroutineContext().ensureActive()
            if (text.isNotBlank()) {
                lines += LineInfo(
                    text = text,
                    box = Rect(box),
                    angle = 0f,
                    orientation = detectOrientation(box, 0f),
                )
            } else if (rec.id != MlKitRecognizer.ID) {
                lines += readBlock(crop, left, top, rec, lang)
            }
            if (crop !== bitmap) crop.recycle()
        }
        tlog(TAG) { "CTD+${rec.id}: ${boxes.size} regions → ${lines.size} lines (lang=$lang)" }
        return OcrResult(lang, lines)
    }

    /**
     * CTD's line map merges the lines of a glowing caption into one box, which a
     * one-line recognizer (PaddleOCR) reads as nothing. ML Kit finds the lines in
     * [crop] (at [cropLeft], [cropTop] on the page); [rec] re-reads each one, and
     * ML Kit's own text stands in where it still reads nothing.
     *
     * Only for a box [rec] read nothing from: ML Kit reads a crop of vertical
     * columns sideways, so a box [rec] could read is better left to it.
     */
    private suspend fun readBlock(
        crop: Bitmap,
        cropLeft: Int,
        cropTop: Int,
        rec: TextRecognizer,
        lang: String,
    ): List<LineInfo> {
        val found = mlKit.recognize(crop, lang, fallbackRecognizer)?.lines.orEmpty()
        tlog(TAG) { "block ${crop.width}x${crop.height}@($cropLeft,$cropTop) → ${found.size} ML Kit lines" }
        return found.mapNotNull { line ->
            val inCrop = Rect(line.box)
            if (!inCrop.intersect(0, 0, crop.width, crop.height) || inCrop.width() < 2 || inCrop.height() < 2) {
                return@mapNotNull null
            }
            val lineCrop = Bitmap.createBitmap(crop, inCrop.left, inCrop.top, inCrop.width(), inCrop.height())
            val reread = runCatching { rec.recognize(lineCrop, lang) }.getOrNull().orEmpty()
            if (lineCrop !== crop) lineCrop.recycle()
            line.copy(
                text = reread.ifBlank { line.text },
                box = Rect(inCrop).apply { offset(cropLeft, cropTop) },
            )
        }
    }

    private suspend fun loadedDetectorOrNull(): CtdDetector? {
        val s = storage ?: return null
        if (!s.isInstalled()) return null
        detector?.let { return it }
        return loadMutex.withLock {
            detector ?: runCatching { CtdDetector.load(ortEnv, s.modelFile.absolutePath) }
                .onFailure { tlog(TAG) { "CTD load failed: ${it.message}" } }
                .getOrNull()
                ?.also { detector = it }
        }
    }

    companion object {
        const val ID = "ctd"
        private const val TAG = "CtdOcr"
        private const val CROP_PADDING_PX = 4
    }
}
