package eu.kanade.tachiyomi.core.translate.ocr

import android.content.Context
import android.graphics.Bitmap
import eu.kanade.tachiyomi.core.translate.ModelState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Detects + recognizes text lines on a page bitmap. This is the one
 * ML-Kit-coupled step the rest of the pipeline is abstracted from — swapping
 * engines (e.g. ML Kit vs a manga-trained detector) doesn't touch clustering,
 * masking, or translation.
 *
 * Engines that need a downloadable model (CTD) override the lifecycle members;
 * the defaults make a no-model engine (ML Kit) "always ready" with nothing to
 * download or manage.
 */
internal interface OcrEngine {
    /** Stable id used for persistence/selection. */
    val id: String

    /** User-facing label for the detector picker. */
    val displayName: String

    /** True if this engine is backed by a downloadable model (shows a manage row). */
    val hasModel: Boolean get() = false

    /**
     * Recognize lines on [bitmap]. [sourceLang] forces a language ("ja"/"ko"/
     * "zh") or, when null/auto, lets the engine detect it. Returns null when
     * nothing was recognized.
     */
    suspend fun recognize(bitmap: Bitmap, sourceLang: String?): OcrResult?

    /** Bind an application context (for model storage paths). Default no-op. */
    fun bind(context: Context) {}

    /**
     * Set the [TextRecognizer] used to read detected crops. Only meaningful for
     * engines that compose a detector + recognizer ([CtdOcrEngine]); fused
     * engines (ML Kit) ignore it. Default no-op.
     */
    fun setRecognizer(recognizer: TextRecognizer) {}

    /** Observable model state for the management UI. Default: always ready. */
    fun stateFlow(): StateFlow<ModelState> = ALWAYS_READY

    /** Download the model if needed. Default no-op (no model). */
    suspend fun ensureModel() {}

    /** Delete the downloaded model. Default no-op. */
    suspend fun deleteModel() {}

    /** Bytes the downloaded model occupies on disk, 0 if none. */
    suspend fun storageBytes(): Long = 0L

    companion object {
        val ALWAYS_READY: StateFlow<ModelState> =
            MutableStateFlow<ModelState>(ModelState.Ready).asStateFlow()
    }
}
