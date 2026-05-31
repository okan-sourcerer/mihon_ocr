package eu.kanade.tachiyomi.core.translate.ocr

import android.graphics.Bitmap
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import com.google.mlkit.vision.text.TextRecognizer as MlKitTextRecognizer

/**
 * Default recognizer: ML Kit's on-device CJK recognizers, bundled with the app
 * (no per-language download). Reads a single detected crop and returns its
 * text; the detector that composes it ([CtdOcrEngine]) supplies the box.
 *
 * Distinct from [MlKitOcrEngine], which keeps detection + recognition fused in
 * one pass. This wrapper exists for the *split* path where a separate detector
 * provides crops.
 */
internal class MlKitRecognizer : TextRecognizer {

    override val id: String = ID
    override val displayName: String = "ML Kit (default)"

    private val recognizers: Map<String, MlKitTextRecognizer> by lazy {
        mapOf(
            TranslateLanguage.JAPANESE to TextRecognition.getClient(
                JapaneseTextRecognizerOptions.Builder().build(),
            ),
            TranslateLanguage.KOREAN to TextRecognition.getClient(
                KoreanTextRecognizerOptions.Builder().build(),
            ),
            TranslateLanguage.CHINESE to TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build(),
            ),
        )
    }

    override suspend fun recognize(crop: Bitmap, lang: String): String {
        val recognizer = recognizers[lang] ?: return ""
        val image = InputImage.fromBitmap(crop, 0)
        val text = runCatching { recognizer.processSuspend(image) }.getOrNull() ?: return ""
        // ML Kit joins blocks/lines with newlines; the crop is one region, so
        // flatten to a single line in the order ML Kit returns.
        return text.text.replace('\n', ' ').trim()
    }

    private suspend fun MlKitTextRecognizer.processSuspend(image: InputImage): Text =
        suspendCancellableCoroutine { cont ->
            process(image)
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }

    companion object {
        const val ID = "mlkit"
    }
}
