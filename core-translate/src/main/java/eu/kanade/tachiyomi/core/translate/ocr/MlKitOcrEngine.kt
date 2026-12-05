package eu.kanade.tachiyomi.core.translate.ocr

import android.graphics.Bitmap
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import eu.kanade.tachiyomi.core.translate.TranslationEngine
import eu.kanade.tachiyomi.core.translate.tlog
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Default OCR engine: ML Kit's on-device recognizers (JP/KO/ZH), which detect
 * and recognize in one pass. Source language is forced or auto-detected by
 * script (see [pickBestRecognition]).
 */
internal class MlKitOcrEngine : OcrEngine {

    override val id: String = ID
    override val displayName: String = "ML Kit (default)"

    private val recognizers: Map<String, TextRecognizer> by lazy {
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

    override suspend fun recognize(
        bitmap: Bitmap,
        sourceLang: String?,
        recognizer: eu.kanade.tachiyomi.core.translate.ocr.TextRecognizer,
    ): OcrResult? {
        val image = InputImage.fromBitmap(bitmap, 0)
        val best = recognizeFor(image, sourceLang) ?: return null
        return OcrResult(sourceLang = best.first, lines = best.second.collectLines())
    }

    /** Recognize with a forced [sourceLang], or auto-detect when null/auto. */
    private suspend fun recognizeFor(image: InputImage, sourceLang: String?): Pair<String, Text>? {
        if (sourceLang != null && sourceLang != TranslationEngine.SOURCE_AUTO) {
            val recognizer = recognizers[sourceLang] ?: return pickBestRecognition(image)
            val text = runCatching { recognizer.processSuspend(image) }.getOrNull() ?: return null
            return sourceLang to text
        }
        return pickBestRecognition(image)
    }

    /**
     * Run all three CJK recognizers and decide the source language by **script**.
     * "Most characters" mis-picks because Han overlaps between kanji and Chinese.
     * Instead, classify the script of the **longest** result — the recognizer
     * that read the page best is almost always the correct-language one, so its
     * output is the reliable sample: kana-heavy → Japanese, hangul-heavy →
     * Korean, otherwise Han-only → Chinese.
     */
    private suspend fun pickBestRecognition(image: InputImage): Pair<String, Text>? = coroutineScope {
        val results = recognizers.map { (lang, recognizer) ->
            async { runCatching { lang to recognizer.processSuspend(image) }.getOrNull() }
        }
            .mapNotNull { it.await() }
            .toMap()
        if (results.isEmpty()) return@coroutineScope null

        val longest = results.entries.maxByOrNull { it.value.text.length }!!
        val kanaFrac = scriptFraction(longest.value.text, ::isKana)
        val hangulFrac = scriptFraction(longest.value.text, ::isHangul)
        val lang = when {
            hangulFrac >= HANGUL_FRACTION -> TranslateLanguage.KOREAN
            kanaFrac >= KANA_FRACTION -> TranslateLanguage.JAPANESE
            else -> TranslateLanguage.CHINESE
        }
        tlog(TAG) {
            "lang detect → $lang (longest=${longest.key}, kana=${"%.2f".format(kanaFrac)} " +
                "hangul=${"%.2f".format(hangulFrac)})"
        }
        results[lang]?.let { lang to it } ?: longest.toPair()
    }

    /** Fraction of non-whitespace chars in [text] matching [pred] (0 if empty). */
    private inline fun scriptFraction(text: String, pred: (Char) -> Boolean): Float {
        var matched = 0
        var total = 0
        for (c in text) {
            if (c.isWhitespace()) continue
            total++
            if (pred(c)) matched++
        }
        return if (total == 0) 0f else matched.toFloat() / total
    }

    /** Hiragana + katakana (incl. half-width katakana). */
    private fun isKana(c: Char): Boolean =
        c in '぀'..'ヿ' || c in 'ｦ'..'ﾝ'

    /** Hangul syllables + jamo. */
    private fun isHangul(c: Char): Boolean =
        c in '가'..'힣' || c in 'ᄀ'..'ᇿ' || c in '㄰'..'㆏'

    private suspend fun TextRecognizer.processSuspend(image: InputImage): Text =
        suspendCancellableCoroutine { cont ->
            process(image)
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }

    private fun Text.collectLines(): List<LineInfo> =
        textBlocks.flatMap { block ->
            block.lines.mapNotNull { line ->
                val box = line.boundingBox ?: return@mapNotNull null
                if (line.text.isBlank()) return@mapNotNull null
                LineInfo(
                    text = line.text,
                    box = box,
                    angle = line.angle,
                    orientation = detectOrientation(box, line.angle),
                )
            }
        }

    companion object {
        const val ID = "mlkit"
        private const val TAG = "MlKitOcr"

        // Script-fraction thresholds for the longest recognizer result. Kana is
        // kept low because kanji-heavy Japanese still carries some kana, while
        // Chinese produces ~none.
        private const val KANA_FRACTION = 0.05f
        private const val HANGUL_FRACTION = 0.15f
    }
}
