package eu.kanade.tachiyomi.core.translate.ocr

import android.content.Context
import android.graphics.Bitmap
import eu.kanade.tachiyomi.core.translate.ModelState
import kotlinx.coroutines.flow.StateFlow

/**
 * Reads the text out of an already-cropped text region. This is the
 * *recognition* half of OCR, split from *detection* so the two can be tuned
 * independently: a detector ([OcrEngine] composing one, e.g. [CtdOcrEngine])
 * finds the boxes, a [TextRecognizer] reads each one.
 *
 * Mirrors [eu.kanade.tachiyomi.core.translate.TranslationProvider]'s
 * per-language model lifecycle: bundled recognizers (ML Kit) are "always
 * ready" with nothing to download, while model-backed ones (PaddleOCR) expose
 * downloadable per-language models the management UI can manage.
 *
 * Language codes are the two-letter forms used elsewhere in the pipeline
 * ("ja"/"ko"/"zh"), matching `com.google.mlkit.nl.translate.TranslateLanguage`.
 */
internal interface TextRecognizer {
    /** Stable id used for persistence/selection. */
    val id: String

    /** User-facing label for the recognizer picker. */
    val displayName: String

    /**
     * True if the recognizer reads with no per-language download (ML Kit's
     * bundled models). False for recognizers whose per-language models the user
     * must fetch first (PaddleOCR) — drives the "needs download" warning.
     */
    val autoDownloads: Boolean get() = true

    /**
     * Source languages this recognizer offers downloadable models for. Drives
     * the per-language rows in the management UI. Empty means nothing the user
     * can download/manage (a bundled recognizer).
     */
    val supportedLangs: List<String> get() = emptyList()

    /**
     * True if this recognizer can read [lang] right now (bundled, or its model
     * is downloaded). When false, a composing engine should fall back to a
     * bundled recognizer rather than getting empty results. Default true
     * (bundled recognizers are always ready).
     */
    fun isReady(lang: String): Boolean = true

    /**
     * Recognize the text in [crop] reading it as [lang] ("ja"/"ko"/"zh").
     * Returns the read text (possibly multi-line, joined in reading order), or
     * an empty string when nothing was read.
     */
    suspend fun recognize(crop: Bitmap, lang: String): String

    /** Bind an application context (for model storage paths). Default no-op. */
    fun bind(context: Context) {}

    /**
     * Observable model state for [lang], for the management UI. Default:
     * always ready (bundled recognizer, nothing to download).
     */
    fun stateFor(lang: String): StateFlow<ModelState> = OcrEngine.ALWAYS_READY

    /** Download the model for [lang] if needed. Default no-op (no model). */
    suspend fun ensureModel(lang: String) {}

    /** Delete the downloaded model for [lang]. Default no-op. */
    suspend fun deleteModel(lang: String) {}

    /**
     * Re-synchronize each supported lang's [stateFor] with what is on disk.
     * Called when the management UI opens. Default no-op.
     */
    suspend fun refreshInstalledState() {}

    /** Total bytes this recognizer's downloaded models occupy on disk. */
    suspend fun storageBytes(): Long = 0L

    /** Delete every downloaded model for this recognizer and reset states. */
    suspend fun clearAll() {}
}

/**
 * Public, app-facing descriptor of a selectable text recognizer (for the
 * picker UI). [downloadable] is true for recognizers backed by per-language
 * models the user must fetch (PaddleOCR) — the settings screen shows
 * download/delete rows for those.
 */
data class RecognizerInfo(
    val id: String,
    val displayName: String,
    val downloadable: Boolean = false,
)
