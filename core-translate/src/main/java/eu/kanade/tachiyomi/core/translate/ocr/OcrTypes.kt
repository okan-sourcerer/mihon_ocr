package eu.kanade.tachiyomi.core.translate.ocr

import android.graphics.Rect
import kotlin.math.abs

/** Reading direction of a recognized text line. */
internal enum class Orientation { HORIZONTAL, VERTICAL }

/**
 * One recognized text line, normalized across OCR engines. The translation
 * pipeline (clustering, transpose, masking, translation) works entirely off
 * this — it never sees an engine's native types.
 */
internal data class LineInfo(
    val text: String,
    val box: Rect,
    val angle: Float,
    val orientation: Orientation,
)

/** Output of an [OcrEngine]: the detected/used source language plus its lines. */
internal data class OcrResult(
    val sourceLang: String,
    val lines: List<LineInfo>,
)

/**
 * Public, app-facing descriptor of a selectable OCR engine (for the picker UI).
 * [downloadable] is true for engines backed by a model the user must fetch
 * (Comic Text Detector) — the settings screen shows a download/delete row for those.
 */
data class OcrEngineInfo(val id: String, val displayName: String, val downloadable: Boolean = false)

/** Infer line reading direction from its box aspect ratio and skew angle. */
internal fun detectOrientation(box: Rect, angle: Float): Orientation {
    val w = box.width().toFloat().coerceAtLeast(1f)
    val h = box.height().toFloat().coerceAtLeast(1f)
    return when {
        abs(angle) >= HORIZONTAL_ANGLE_THRESHOLD -> Orientation.VERTICAL
        h / w >= VERTICAL_ASPECT_RATIO -> Orientation.VERTICAL
        else -> Orientation.HORIZONTAL
    }
}

private const val HORIZONTAL_ANGLE_THRESHOLD = 45f
private const val VERTICAL_ASPECT_RATIO = 1.5f
