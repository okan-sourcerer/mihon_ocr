package eu.kanade.tachiyomi.core.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.nl.translate.TranslateLanguage
import eu.kanade.tachiyomi.core.translate.ocr.CtdOcrEngine
import eu.kanade.tachiyomi.core.translate.ocr.LineInfo
import eu.kanade.tachiyomi.core.translate.ocr.MlKitOcrEngine
import eu.kanade.tachiyomi.core.translate.ocr.MlKitRecognizer
import eu.kanade.tachiyomi.core.translate.ocr.OcrEngine
import eu.kanade.tachiyomi.core.translate.ocr.OcrEngineInfo
import eu.kanade.tachiyomi.core.translate.ocr.OcrResult
import eu.kanade.tachiyomi.core.translate.ocr.Orientation
import eu.kanade.tachiyomi.core.translate.ocr.PaddleRecognizer
import eu.kanade.tachiyomi.core.translate.ocr.TextReader
import eu.kanade.tachiyomi.core.translate.ocr.TextRecognizer
import eu.kanade.tachiyomi.core.translate.ocr.isOrientationAmbiguous
import eu.kanade.tachiyomi.core.translate.ocr.isolateLightLettering
import eu.kanade.tachiyomi.core.translate.provider.LlmTranslationProvider
import eu.kanade.tachiyomi.core.translate.provider.MlKitTranslationProvider
import eu.kanade.tachiyomi.core.translate.provider.NllbTranslationProvider
import eu.kanade.tachiyomi.core.translate.provider.OpusMtTranslationProvider
import eu.kanade.tachiyomi.core.translate.provider.opus.OpusVariant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Vertical placement of the rendered text within its [TranslatedBlock.boundingBox]. */
enum class VerticalAlign { TOP, CENTER, BOTTOM }

/**
 * Thrown by [TranslationEngine.recognizeAndTranslate] when the active provider
 * needs the [sourceLang]→target model downloaded first. The reader catches this
 * to prompt the user to download it instead of silently leaving text untranslated.
 */
class TranslationModelNotReadyException(val sourceLang: String) : Exception()

data class TranslatedBlock(
    val originalText: String,
    val translatedText: String,
    /**
     * Where the translated text should be rendered. For vertical-source
     * clusters this is the *transposed* union rect so English fits naturally
     * horizontally. Always in source-bitmap coordinates.
     */
    val boundingBox: Rect,
    /**
     * Per-line (or per-sub-block) source-coordinate rectangles that should be
     * masked over the original ink. Distinct from [boundingBox] because:
     *  - These are NOT transposed for vertical-source clusters — they mask
     *    the original character positions, not the rendering area.
     *  - Each rect is tight around one line's ink, so the gaps between lines
     *    stay as the bubble's real pixels instead of being repainted.
     * Renderers should fill each rect separately with a per-rect sampled
     * background color.
     */
    val maskRects: List<Rect>,
    val angle: Float,
    /** Detected source language ("ja"/"ko"/"zh"); used for cross-page re-translation. */
    val sourceLang: String,
    /** True if the source cluster read vertically (used by cross-page stitching). */
    val isVertical: Boolean,
    /**
     * Where to place the text within [boundingBox]. Normally [VerticalAlign.CENTER];
     * cross-page stitching sets BOTTOM on the upper fragment and TOP on the lower
     * one so the split sentence meets at the page seam.
     */
    val verticalAlign: VerticalAlign = VerticalAlign.CENTER,
)

/**
 * Owns OCR (ML Kit text recognizers for JP/KO/ZH), line clustering, and
 * orchestrates the translation pipeline. The actual text-to-text translation
 * step is delegated to a [TranslationProvider] selected via [activeProvider],
 * so we can swap ML Kit out for OPUS-MT, NLLB, etc. without touching the
 * pipeline.
 */
object TranslationEngine {

    // ─── OCR engine (text detection + recognition) ──────────────────────────
    private val ocrEngines: List<OcrEngine> = listOf(MlKitOcrEngine(), CtdOcrEngine())

    /** OCR engines, for the model management UI. */
    val availableOcrEngines: List<OcrEngineInfo> =
        ocrEngines.map { OcrEngineInfo(it.id, it.displayName, it.hasModel) }

    // ─── Text recognizer (reads detected crops; composed by split OCR engines) ──
    private val recognizers: List<TextRecognizer> = listOf(MlKitRecognizer(), PaddleRecognizer())

    private fun ocrEngine(id: String): OcrEngine = ocrEngines.first { it.id == id }

    private fun recognizer(id: String): TextRecognizer = recognizers.first { it.id == id }

    fun recognizerDisplayName(id: String): String = recognizers.firstOrNull { it.id == id }?.displayName ?: id

    // ─── Per-language choices ───────────────────────────────────────────────
    private val textReaders = ConcurrentHashMap<String, TextReader>()
    private val providers = ConcurrentHashMap<String, TranslationProvider>()

    /** The language everything is translated into. */
    @Volatile
    var targetLang: String = "en"
        private set

    fun setTargetLang(code: String) {
        targetLang = code
    }

    /** Target languages offered by the providers that have downloadable sources. */
    val targetLanguages: List<String>
        get() = availableProviders
            .filter { it.supportedSources.isNotEmpty() }
            .flatMap { it.supportedTargets }
            .distinct()
            .filterNot { it in SUPPORTED_SOURCE_LANGS }

    /** Text readers that can read [lang]. */
    fun textReadersFor(lang: String): List<TextReader> =
        TextReader.entries.filter { reader ->
            val rec = recognizer(reader.recognizerId)
            rec.autoDownloads || lang in rec.supportedLangs
        }

    fun textReaderFor(lang: String): TextReader = textReaders[lang] ?: TextReader.MLKIT

    fun setTextReader(lang: String, id: String) {
        val match = textReadersFor(lang).firstOrNull { it.id == id } ?: return
        if (textReaders.put(lang, match) != match) tlog(TAG) { "text reader for $lang → ${match.id}" }
    }

    /** Translators that have a model for [lang] and support the current target. */
    fun providersFor(lang: String): List<TranslationProvider> =
        availableProviders.filter { lang in it.supportedSources && targetLang in it.supportedTargets }

    fun providerFor(lang: String): TranslationProvider = providers[lang] ?: availableProviders.first()

    fun setProvider(lang: String, id: String) {
        val match = providersFor(lang).firstOrNull { it.id == id } ?: return
        if (providers.put(lang, match) != match) tlog(TAG) { "translator for $lang → ${match.id}" }
    }

    /**
     * Combined model state of everything [lang]'s current text reader and
     * translator need, for the per-language row in the management UI.
     */
    fun languageState(lang: String, target: String): Flow<ModelState> {
        val reader = textReaderFor(lang)
        val rec = recognizer(reader.recognizerId)
        val states = buildList {
            add(ocrEngine(reader.detectorId).stateFlow())
            add(rec.stateFor(lang))
            add(providerFor(lang).stateFor(lang, target))
        }
        return combine(states) { it.toList().combined() }
    }

    /** Downloads every model [lang]'s current text reader and translator need. */
    suspend fun ensureLanguage(lang: String, target: String) {
        val reader = textReaderFor(lang)
        ocrEngine(reader.detectorId).ensureModel()
        recognizer(reader.recognizerId).ensureModel(lang)
        providerFor(lang).ensureModel(lang, target)
    }

    /**
     * Deletes [lang]'s models from every translator and recognizer, not only
     * the current choices, so switching engines leaves nothing behind. The
     * shared detector model stays.
     */
    suspend fun deleteLanguage(lang: String, target: String) {
        availableProviders.forEach { provider ->
            // A shared model must stay while another supported language still points at it.
            val stillUsed = provider.hasSharedModel &&
                provider != providerFor(lang) &&
                SUPPORTED_SOURCE_LANGS.any { other -> other != lang && providerFor(other) == provider }
            // A provider without the target still owns the source model; delete
            // it under one of its own targets.
            val providerTarget = if (target in provider.supportedTargets) {
                target
            } else {
                provider.supportedTargets.firstOrNull() ?: "en"
            }
            if (!stillUsed) runCatching { provider.deleteModel(lang, providerTarget) }
        }
        recognizers.forEach { runCatching { it.deleteModel(lang) } }
    }

    private fun List<ModelState>.combined(): ModelState =
        firstOrNull { it is ModelState.Failed }
            ?: filterIsInstance<ModelState.Downloading>().minByOrNull { it.progress }
            ?: if (all { it is ModelState.Ready }) ModelState.Ready else ModelState.NotInstalled

    /** Emitted when the selected recognizer's model is missing and a page fell back to ML Kit. */
    data class RecognizerFallback(val recognizerId: String, val lang: String)

    private val _recognizerFallbacks = MutableSharedFlow<RecognizerFallback>(extraBufferCapacity = 8)
    val recognizerFallbacks: SharedFlow<RecognizerFallback> = _recognizerFallbacks.asSharedFlow()

    /** Reported by a composing engine when it had to fall back (see [CtdOcrEngine]). */
    internal fun reportRecognizerFallback(recognizerId: String, lang: String) {
        _recognizerFallbacks.tryEmit(RecognizerFallback(recognizerId, lang))
    }

    /** Re-reads which recognizer models are on disk (when the management UI opens). */
    suspend fun refreshRecognizerStates() {
        recognizers.forEach { runCatching { it.refreshInstalledState() } }
    }

    /** Bind OCR engines + recognizers to an app context (call at startup). */
    fun bindOcr(context: Context) {
        recognizers.forEach { it.bind(context) }
        ocrEngines.forEach { it.bind(context) }
    }

    /** Observable model state for the OCR engine [id] (for the detector UI). */
    fun ocrModelState(id: String): StateFlow<ModelState> =
        (ocrEngines.firstOrNull { it.id == id } ?: ocrEngines.first()).stateFlow()

    suspend fun ensureOcrModel(id: String) {
        ocrEngines.firstOrNull { it.id == id }?.ensureModel()
    }

    suspend fun deleteOcrModel(id: String) {
        ocrEngines.firstOrNull { it.id == id }?.deleteModel()
    }

    val availableProviders: List<TranslationProvider> = listOf(
        MlKitTranslationProvider(),
        OpusMtTranslationProvider(OpusVariant.FP32),
        OpusMtTranslationProvider(OpusVariant.QUANTIZED),
        LlmTranslationProvider(),
        NllbTranslationProvider(),
    )

    /** The translator whose single model serves every language (TranslateGemma). */
    val sharedProvider: TranslationProvider = availableProviders.first { it.hasSharedModel }

    // ─── Honorific preservation ─────────────────────────────────────────────
    @Volatile
    private var keepHonorifics: Boolean = true

    /** Toggle romanized honorific preservation (san/kun/sunbae/…). Set at reader open. */
    fun setKeepHonorifics(enabled: Boolean) {
        keepHonorifics = enabled
    }

    /**
     * Translate a page's texts via [provider] in one call, optionally protecting
     * CJK honorifics so they survive as romanized forms instead of being
     * dropped/mistranslated.
     */
    private suspend fun translateAllProtected(
        provider: TranslationProvider,
        texts: List<String>,
        source: String,
        target: String,
        characters: List<SeriesCharacter>,
    ): List<String> = withHonorifics(provider, texts, source) {
        provider.translateAll(it, source, target, keepHonorifics, characters)
    }

    /**
     * Translate running text such as series info with [sourceLang]'s translator.
     * Page and seam dialogue goes through [recognizeAndTranslate] / [translateSeam].
     */
    suspend fun translateText(text: String, sourceLang: String, targetLang: String): String {
        val provider = providerFor(sourceLang)
        return withHonorifics(provider, listOf(text), sourceLang) {
            listOf(provider.translate(it.single(), sourceLang, targetLang))
        }.single()
    }

    private suspend fun withHonorifics(
        provider: TranslationProvider,
        texts: List<String>,
        source: String,
        translateTexts: suspend (List<String>) -> List<String>,
    ): List<String> {
        if (!keepHonorifics) return translateTexts(texts)
        if (provider.keepsRomanizedWords) {
            val romanized = texts.map { Honorifics.romanize(GenreTerms.apply(it, source), source) }
            val translated = translateTexts(romanized)
            return texts.mapIndexed { i, original ->
                // An unchanged result is a pass-through of the romanized input; keep the
                // original so the "translation unchanged" check still skips it.
                if (translated[i] == romanized[i]) original else translated[i]
            }
        }
        val protectedTexts = texts.map { Honorifics.protect(it, source) }
        val translated = translateTexts(protectedTexts.map { it.text })
        return texts.mapIndexed { i, original ->
            val out = translated[i]
            // An unchanged result is a pass-through of the protected input; keep the
            // original so the "translation unchanged" check still skips it.
            if (out == protectedTexts[i].text) original else Honorifics.restore(out, protectedTexts[i].restore)
        }
    }

    /** Total on-disk bytes used by all downloaded translation + OCR models. */
    suspend fun totalStorageBytes(): Long =
        availableProviders.sumOf { runCatching { it.storageBytes() }.getOrDefault(0L) } +
            ocrEngines.sumOf { runCatching { it.storageBytes() }.getOrDefault(0L) } +
            recognizers.sumOf { runCatching { it.storageBytes() }.getOrDefault(0L) }

    /** Delete every downloaded model across all providers, OCR engines, recognizers. */
    suspend fun clearAllModels() {
        availableProviders.forEach { runCatching { it.clearAll() } }
        ocrEngines.forEach { runCatching { it.deleteModel() } }
        recognizers.forEach { runCatching { it.clearAll() } }
    }

    /**
     * True if [sourceLang]'s translator needs the user to download the model for
     * [sourceLang]→[targetLang] before it can translate. Always false for
     * providers that download on demand (ML Kit).
     */
    fun needsDownload(sourceLang: String, targetLang: String): Boolean {
        val provider = providerFor(sourceLang)
        return !provider.autoDownloads &&
            provider.stateFor(sourceLang, targetLang).value !is ModelState.Ready
    }

    /**
     * @param sourceLang force a specific source language ("ja"/"ko"/"zh"),
     * skipping auto-detection. [SOURCE_AUTO] (or null) runs all recognizers and
     * picks by script — see [pickBestRecognition]. A per-series override lets the
     * user pin the language when CJK auto-detection guesses wrong.
     */
    suspend fun recognizeAndTranslate(
        bitmap: Bitmap,
        targetLang: String,
        sourceLang: String? = null,
        characters: List<SeriesCharacter> = emptyList(),
    ): List<TranslatedBlock> = withContext(Dispatchers.Default) {
        tlog(TAG) {
            "─── translate request: ${bitmap.width}x${bitmap.height} → $targetLang " +
                "(src=${sourceLang ?: SOURCE_AUTO}) ───"
        }
        val clusters = readAndCluster(bitmap, sourceLang) ?: return@withContext emptyList()
        val detectedLang = clusters.sourceLang

        // For providers that don't auto-download (OPUS/NLLB), bail loudly when the
        // model for the (now-known) source language isn't installed — the caller
        // surfaces a message instead of silently rendering the original.
        if (needsDownload(detectedLang, targetLang)) {
            tlog(TAG) { "model not installed for $detectedLang→$targetLang" }
            throw TranslationModelNotReadyException(detectedLang)
        }

        translateClusters(clusters.clusterTexts, clusters.crossReads, detectedLang, bitmap, targetLang, characters)
    }

    /**
     * Translate only the clusters whose box reaches above and below [seamY] in
     * [bitmap]. Used for the seam between two webtoon pages: the other clusters
     * belong to one page and are already translated.
     */
    suspend fun translateSeam(
        bitmap: Bitmap,
        seamY: Int,
        sourceLang: String,
        targetLang: String,
        characters: List<SeriesCharacter> = emptyList(),
    ): List<TranslatedBlock> = withContext(Dispatchers.Default) {
        tlog(TAG) {
            "─── seam translate request: ${bitmap.width}x${bitmap.height} @y=$seamY → $targetLang " +
                "(src=$sourceLang) ───"
        }
        val clusters = readAndCluster(bitmap, sourceLang) ?: return@withContext emptyList()
        val detectedLang = clusters.sourceLang

        if (needsDownload(detectedLang, targetLang)) {
            tlog(TAG) { "model not installed for $detectedLang→$targetLang" }
            return@withContext emptyList()
        }

        val seamClusters = clusters.clusterTexts.filter { it.box.top < seamY && it.box.bottom > seamY }
        tlog(TAG) { "seam clusters crossing y=$seamY: ${seamClusters.size}" }
        translateClusters(seamClusters, clusters.crossReads, detectedLang, bitmap, targetLang, characters)
    }

    private class PageClusters(
        val sourceLang: String,
        val crossReads: List<LineInfo>,
        val clusterTexts: List<ClusterText>,
    )

    private suspend fun readAndCluster(bitmap: Bitmap, pinnedLang: String?): PageClusters? {
        val result = readPage(bitmap, pinnedLang) ?: run {
            tlog(TAG) { "no recognition result" }
            return null
        }
        val sourceLang = result.sourceLang
        val lines = result.lines
        val provider = providerFor(sourceLang)
        tlog(TAG) { "detected source=$sourceLang, lines=${lines.size}, provider=${provider.id}" }

        // If the page has no text in a source script we translate (all our sources
        // are CJK), there's nothing to do — and we must NOT prompt for a model
        // download. Covers already-English pages and ones mis-detected as zh. This
        // runs before needsDownload() so OPUS/NLLB don't ask the user to download a
        // model for a page that has nothing translatable on it.
        if (lines.none { containsSourceScript(it.text) }) {
            tlog(TAG) { "no CJK source text on page — leaving original (no model prompt)" }
            return null
        }

        lines.forEachIndexed { i, line ->
            tlog(TAG) {
                "  line[$i] orient=${line.orientation} angle=${"%.1f".format(line.angle)} " +
                    "bbox=${line.box.width()}x${line.box.height()}@(${line.box.left},${line.box.top}) " +
                    "text=「${line.text}」"
            }
        }

        // ML Kit also "reads" vertical text sideways, returning horizontal lines
        // that cut across the columns (one glyph from each). Their text is
        // garbage, but their boxes can hold ink no real line covers (a lone
        // last-column glyph), so they stay on as erase-only masks.
        val (crossReads, readLines) = lines.partition { it.isCrossReadOf(lines) }
        if (crossReads.isNotEmpty()) {
            tlog(TAG) {
                "dropped ${crossReads.size} cross-read lines: ${crossReads.joinToString { "「${it.text}」" }}"
            }
        }

        val clusters = clusterLines(readLines)
        tlog(TAG) { "clustered ${lines.size} lines → ${clusters.size} clusters" }

        val clusterTexts = clusters.mapIndexedNotNull { ci, cluster -> clusterSourceText(cluster, ci, sourceLang) }
        val reread = if (textReaderFor(sourceLang) == TextReader.MLKIT) {
            clusterTexts.map { clusterText ->
                // Only the text is replaced: sortedLines and box stay, because the masks must
                // cover the outline and glow too, and the re-read boxes hug the bare glyphs.
                rereadLightLettering(bitmap, clusterText, sourceLang)?.let { clusterText.copy(original = it) }
                    ?: clusterText
            }
        } else {
            clusterTexts
        }
        return PageClusters(sourceLang, crossReads, reread)
    }

    private suspend fun translateClusters(
        clusterTexts: List<ClusterText>,
        crossReads: List<LineInfo>,
        sourceLang: String,
        bitmap: Bitmap,
        targetLang: String,
        characters: List<SeriesCharacter>,
    ): List<TranslatedBlock> {
        val provider = providerFor(sourceLang)
        val ordered = clusterTexts.sortedInPageReadingOrder(sourceLang)
        val translatedTexts = translateAllProtected(
            provider,
            ordered.map { it.original },
            sourceLang,
            targetLang,
            characters,
        )
        return ordered.mapIndexedNotNull { ci, clusterText ->
            translatedBlock(clusterText, translatedTexts[ci], ci, crossReads, bitmap, sourceLang)
        }
    }

    private fun clusterSourceText(cluster: Cluster, index: Int, sourceLang: String): ClusterText? {
        val orientation = cluster.orientation
        val sorted = cluster.lines.sortedInReadingOrder(orientation)
        // Furigana read as their own thin lines would add each reading a
        // second time to the source ("本当ほんとう"). Keep them as masks only.
        val furigana = if (sourceLang == TranslateLanguage.JAPANESE) {
            sorted.furigana(orientation)
        } else {
            emptySet()
        }
        val textLines = sorted.filterNot { it in furigana }.ifEmpty { sorted }
        if (furigana.isNotEmpty()) {
            tlog(TAG) {
                "  cluster[$index] furigana kept out of the text: ${furigana.joinToString { "「${it.text}」" }}"
            }
        }
        val original = SourceScript.joinLines(textLines.map { it.text }, sourceLang)

        // Skip text that isn't in a source script we translate. All our
        // sources are CJK, so a cluster with no CJK characters is not
        // ours to translate — e.g. already-English captions/SFX, text the
        // scanlator localized, or text on a page whose language was
        // mis-detected (English wrongly reported as zh). Leaving it
        // untouched avoids re-rendering identical text (which looks worse
        // than the original).
        if (!containsSourceScript(original)) {
            tlog(TAG) { "  cluster[$index] skipped (no CJK source script): 「$original」" }
            return null
        }
        return ClusterText(orientation, sorted, original, sorted.unionBox())
    }

    /**
     * Page reading order: bands by vertical span, left to right — or right to
     * left for Japanese, whose panels read that way.
     */
    private fun List<ClusterText>.sortedInPageReadingOrder(sourceLang: String): List<ClusterText> {
        val japanese = sourceLang == TranslateLanguage.JAPANESE
        return sortedInBands(
            across = { it.box.top..it.box.bottom },
            along = { if (japanese) -it.box.right else it.box.left },
            bandsReversed = false,
        )
    }

    private fun translatedBlock(
        clusterText: ClusterText,
        translated: String,
        index: Int,
        crossReads: List<LineInfo>,
        bitmap: Bitmap,
        sourceLang: String,
    ): TranslatedBlock? {
        tlog(TAG) {
            "  cluster[$index] orient=${clusterText.orientation} linesInCluster=${clusterText.sortedLines.size}\n" +
                "    original:   「${clusterText.original}」\n" +
                "    translated: 「$translated」"
        }

        // If the provider returned essentially the same text we changed
        // nothing — don't overlay it (re-drawing the original only
        // degrades it). Catches pass-through of already-target-language
        // text and untranslatable tokens.
        if (translated.isBlank() || translated.trim().equals(clusterText.original.trim(), ignoreCase = true)) {
            tlog(TAG) { "  cluster[$index] skipped (translation unchanged): 「${clusterText.original}」" }
            return null
        }

        val rawBox = clusterText.box
        val (renderBox, renderAngle) = if (clusterText.orientation == Orientation.VERTICAL) {
            boundedTransposeRect(rawBox, bitmap.width, bitmap.height) to 0f
        } else {
            rawBox to clusterText.sortedLines.medianAngle()
        }
        // Per-line masks — tight around the actual ink, slightly
        // inflated to cover anti-aliased character edges. Inflate by
        // the glyph size (the box's short side): a vertical column's
        // height is its length, which over-erased bubble borders.
        val masks = (clusterText.sortedLines + crossReads.filter { Rect.intersects(it.box, rawBox) }).map { line ->
            val inflate = (min(line.box.width(), line.box.height()) * MASK_INFLATE_RATIO)
                .toInt()
                .coerceAtLeast(MASK_INFLATE_MIN_PX)
            Rect(line.box).apply { inset(-inflate, -inflate) }
        }
        return TranslatedBlock(
            originalText = clusterText.original,
            translatedText = translated,
            boundingBox = renderBox,
            maskRects = masks,
            angle = renderAngle,
            sourceLang = sourceLang,
            isVertical = clusterText.orientation == Orientation.VERTICAL,
        )
    }

    /**
     * Reads [bitmap] with the text reader of its language: [pinnedLang], or the
     * one ML Kit's script vote detects. That vote already reads the page, so
     * its lines are kept when ML Kit is also the language's reader.
     */
    private suspend fun readPage(bitmap: Bitmap, pinnedLang: String?): OcrResult? {
        val mlKitRecognizer = recognizer(MlKitRecognizer.ID)
        val lang = pinnedLang?.takeIf { it != SOURCE_AUTO }
            ?: run {
                val detected = ocrEngine(MlKitOcrEngine.ID).recognize(bitmap, SOURCE_AUTO, mlKitRecognizer)
                    ?: return null
                if (textReaderFor(detected.sourceLang) == TextReader.MLKIT) return detected
                detected.sourceLang
            }
        val reader = textReaderFor(lang)
        tlog(TAG) { "text reader for $lang: ${reader.id}" }
        return ocrEngine(reader.detectorId).recognize(bitmap, lang, recognizer(reader.recognizerId))
    }

    private suspend fun rereadLightLettering(
        bitmap: Bitmap,
        clusterText: ClusterText,
        sourceLang: String,
    ): String? {
        val box = clusterText.box
        val pad = (min(box.width(), box.height()) * REREAD_CROP_PAD_RATIO).roundToInt()
        val crop = Rect(
            (box.left - pad).coerceAtLeast(0),
            (box.top - pad).coerceAtLeast(0),
            (box.right + pad).coerceAtMost(bitmap.width),
            (box.bottom + pad).coerceAtMost(bitmap.height),
        )
        if (crop.width() < REREAD_MIN_CROP_PX || crop.height() < REREAD_MIN_CROP_PX) return null
        val pixels = IntArray(crop.width() * crop.height())
        bitmap.getPixels(pixels, 0, crop.width(), crop.left, crop.top, crop.width(), crop.height())
        val luma = IntArray(pixels.size) { i ->
            val p = pixels[i]
            (299 * ((p shr 16) and 0xFF) + 587 * ((p shr 8) and 0xFF) + 114 * (p and 0xFF)) / 1000
        }
        val mask = isolateLightLettering(luma, crop.width(), crop.height()) ?: return null
        val glyphBitmap = Bitmap.createBitmap(crop.width(), crop.height(), Bitmap.Config.ARGB_8888)
        val glyphPixels = IntArray(pixels.size) { i ->
            if (mask[i]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        glyphBitmap.setPixels(glyphPixels, 0, crop.width(), 0, 0, crop.width(), crop.height())
        val result = ocrEngine(MlKitOcrEngine.ID).recognize(glyphBitmap, sourceLang, recognizer(MlKitRecognizer.ID))
            ?: return null
        val text = SourceScript.joinLines(
            result.lines.sortedInReadingOrder(clusterText.orientation).map { it.text },
            sourceLang,
        )
        if (!containsSourceScript(text) || text.length < REREAD_MIN_LENGTH_RATIO * clusterText.original.length) {
            tlog(TAG) { "  light-lettering re-read rejected: 「$text」 (was 「${clusterText.original}」)" }
            return null
        }
        tlog(TAG) { "  light-lettering re-read: 「${clusterText.original}」 → 「$text」" }
        return text
    }

    // ------------------------------------------------------------------------
    // Line clustering — re-group ML Kit's geometric blocks into semantic
    // bubbles using line-height-based proximity rules. See the chat history /
    // ADR 0001 for rationale.
    // ------------------------------------------------------------------------

    private data class Cluster(
        val lines: List<LineInfo>,
        val orientation: Orientation,
    )

    private data class ClusterText(
        val orientation: Orientation,
        val sortedLines: List<LineInfo>,
        val original: String,
        val box: Rect,
    )

    private fun clusterLines(lines: List<LineInfo>): List<Cluster> {
        if (lines.isEmpty()) return emptyList()

        val parent = IntArray(lines.size) { it }

        fun find(x: Int): Int {
            var root = x
            while (parent[root] != root) root = parent[root]
            var cur = x
            while (parent[cur] != cur) {
                val next = parent[cur]
                parent[cur] = root
                cur = next
            }
            return root
        }

        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[ra] = rb
        }

        for (i in lines.indices) {
            for (j in i + 1 until lines.size) {
                if (shouldMerge(lines[i], lines[j])) union(i, j)
            }
        }

        // Two real clusters never overlap, but a mis-segmented bubble (ML Kit
        // reading vertical text in sideways fragments) yields several that do;
        // each would draw its own translation on top of the others. Fold
        // clusters whose boxes overlap substantially into one, until stable.
        var merged = true
        while (merged) {
            merged = false
            val roots = lines.indices.map { find(it) }.distinct()
            val boxes = roots.associateWith { r -> lines.filterIndexed { i, _ -> find(i) == r }.unionBox() }
            loop@ for (a in roots.indices) {
                for (b in a + 1 until roots.size) {
                    val ba = boxes.getValue(roots[a])
                    val bb = boxes.getValue(roots[b])
                    val inter = Rect()
                    if (!inter.setIntersect(ba, bb)) continue
                    val smaller = min(ba.width() * ba.height(), bb.width() * bb.height())
                    if (smaller > 0 && inter.width() * inter.height() >= CLUSTER_OVERLAP_MERGE * smaller) {
                        union(roots[a], roots[b])
                        merged = true
                        break@loop
                    }
                }
            }
        }

        return lines
            .withIndex()
            .groupBy { (idx, _) -> find(idx) }
            .values
            .map { entries ->
                val members = entries.map { it.value }
                Cluster(
                    lines = members,
                    orientation = members.dominantOrientation(),
                )
            }
    }

    private fun shouldMerge(a: LineInfo, b: LineInfo): Boolean {
        // A near-square line can join either orientation's cluster; otherwise
        // only lines that read the same way merge.
        val candidates = when {
            a.isOrientationAmbiguous && b.isOrientationAmbiguous -> Orientation.entries
            a.isOrientationAmbiguous -> listOf(b.orientation)
            b.isOrientationAmbiguous -> listOf(a.orientation)
            a.orientation == b.orientation -> listOf(a.orientation)
            else -> return false
        }
        return candidates.any { mergesAs(it, a, b) }
    }

    private fun mergesAs(orientation: Orientation, a: LineInfo, b: LineInfo): Boolean {
        return when (orientation) {
            Orientation.HORIZONTAL -> {
                val perpGap = verticalGap(a.box, b.box)
                val parallelOverlap = horizontalOverlap(a.box, b.box)
                val smallerHeight = min(a.box.height(), b.box.height())
                val narrowerWidth = min(a.box.width(), b.box.width())
                if (smallerHeight == 0 || narrowerWidth == 0) return false

                perpGap <= MERGE_GAP_RATIO * smallerHeight &&
                    perpGap <= MAX_GAP_RATIO * smallerHeight &&
                    parallelOverlap >= OVERLAP_RATIO * narrowerWidth
            }
            Orientation.VERTICAL -> {
                val perpGap = horizontalGap(a.box, b.box)
                val parallelOverlap = verticalOverlap(a.box, b.box)
                val smallerColumnWidth = min(a.box.width(), b.box.width())
                val narrowerHeight = min(a.box.height(), b.box.height())
                if (smallerColumnWidth == 0 || narrowerHeight == 0) return false

                perpGap <= MERGE_GAP_RATIO * smallerColumnWidth &&
                    perpGap <= MAX_GAP_RATIO * smallerColumnWidth &&
                    parallelOverlap >= OVERLAP_RATIO * narrowerHeight
            }
        }
    }

    /**
     * True if this is a horizontal line laid across a column ML Kit explicitly
     * read as vertical (|angle| ≥ 45°): it spans most of the column's width and
     * sits inside its height. Real text lines never overlap each other like
     * that. CTD lines carry no angle, so they are never treated as cross-reads.
     */
    private fun LineInfo.isCrossReadOf(all: List<LineInfo>): Boolean {
        if (orientation != Orientation.HORIZONTAL || isOrientationAmbiguous) return false
        if (abs(angle) >= CROSS_READ_ANGLE) return false
        return all.any { v ->
            v !== this &&
                v.orientation == Orientation.VERTICAL &&
                abs(v.angle) >= CROSS_READ_ANGLE &&
                horizontalOverlap(box, v.box) >= CROSS_READ_SPAN * v.box.width() &&
                verticalOverlap(box, v.box) >= CROSS_READ_SPAN * box.height()
        }
    }

    private fun verticalGap(a: Rect, b: Rect): Int =
        max(0, max(a.top, b.top) - min(a.bottom, b.bottom))

    private fun horizontalGap(a: Rect, b: Rect): Int =
        max(0, max(a.left, b.left) - min(a.right, b.right))

    private fun horizontalOverlap(a: Rect, b: Rect): Int =
        max(0, min(a.right, b.right) - max(a.left, b.left))

    private fun verticalOverlap(a: Rect, b: Rect): Int =
        max(0, min(a.bottom, b.bottom) - max(a.top, b.top))

    private fun List<LineInfo>.dominantOrientation(): Orientation {
        // Near-square lines carry no direction; let the decided ones vote.
        val voters = filterNot { it.isOrientationAmbiguous }.ifEmpty { this }
        val horizontals = voters.count { it.orientation == Orientation.HORIZONTAL }
        return if (horizontals * 2 >= voters.size) Orientation.HORIZONTAL else Orientation.VERTICAL
    }

    private fun List<LineInfo>.sortedInReadingOrder(orientation: Orientation): List<LineInfo> =
        when (orientation) {
            Orientation.HORIZONTAL -> sortedInBands(
                across = { it.box.top..it.box.bottom },
                along = { it.box.left },
                bandsReversed = false,
            )
            Orientation.VERTICAL -> sortedInBands(
                across = { it.box.left..it.box.right },
                along = { it.box.top },
                bandsReversed = true,
            )
        }

    /**
     * Lines that look like furigana: kana-only and much thinner across the
     * reading direction than the cluster's typical line.
     */
    private fun List<LineInfo>.furigana(orientation: Orientation): Set<LineInfo> {
        if (size < 2) return emptySet()
        fun LineInfo.thickness() = if (orientation == Orientation.VERTICAL) box.width() else box.height()
        val median = map { it.thickness() }.sorted()[size / 2]
        if (median <= 0) return emptySet()
        return filterTo(HashSet()) { line ->
            line.thickness() < FURIGANA_THICKNESS_RATIO * median &&
                line.text.isNotBlank() &&
                line.text.all { it.isWhitespace() || it in '\u3041'..'\u3096' || it in '\u30A1'..'\u30FC' }
        }
    }

    private fun List<LineInfo>.unionBox(): Rect {
        val first = first().box
        var l = first.left
        var t = first.top
        var r = first.right
        var b = first.bottom
        for (i in 1 until size) {
            val box = this[i].box
            l = min(l, box.left)
            t = min(t, box.top)
            r = max(r, box.right)
            b = max(b, box.bottom)
        }
        return Rect(l, t, r, b)
    }

    private fun List<LineInfo>.medianAngle(): Float {
        val sorted = map { it.angle }.sorted()
        return sorted[sorted.size / 2]
    }

    /**
     * Reshape a vertical cluster's (tall, narrow) union rect toward landscape so
     * the horizontal English translation has room to render — but only up to
     * [MAX_VERTICAL_WIDEN]× the bubble's own width, with area preserved, and the
     * result shifted/clamped to stay on the page.
     *
     * The old approach was a full transpose (swap width↔height), which for a
     * tall single-column Japanese bubble produced a box several times wider than
     * the bubble, spilling past it and off-screen. Capping the widen factor (and
     * never *shrinking* a wide multi-column bubble — k is clamped ≥ 1) keeps the
     * text inside a sane area while still giving narrow columns breathing room.
     */
    private fun boundedTransposeRect(r: Rect, imgW: Int, imgH: Int): Rect {
        val w = r.width().coerceAtLeast(1)
        val h = r.height().coerceAtLeast(1)
        val k = (h.toFloat() / w).coerceIn(1f, MAX_VERTICAL_WIDEN)
        val newW = (w * k).roundToInt().coerceAtMost(imgW)
        val newH = (h / k).roundToInt().coerceAtMost(imgH)
        var left = r.centerX() - newW / 2
        var top = r.centerY() - newH / 2
        // Shift back inside the page when the centered box spills past an edge.
        if (left < 0) left = 0
        if (top < 0) top = 0
        if (left + newW > imgW) left = imgW - newW
        if (top + newH > imgH) top = imgH - newH
        return Rect(left, top, left + newW, top + newH)
    }

    /**
     * True if [text] holds a source script we translate. Used to skip clusters
     * that are already Latin/English so we don't re-render them over the page.
     * See [SourceScript], which the series-info path shares.
     */
    private fun containsSourceScript(text: String): Boolean =
        SourceScript.containsSourceScript(text)

    private const val TAG = "TranslationEngine"
    private const val REREAD_CROP_PAD_RATIO = 0.25f
    private const val REREAD_MIN_CROP_PX = 8
    private const val REREAD_MIN_LENGTH_RATIO = 0.6f
    private const val MASK_INFLATE_RATIO = 0.12f
    private const val MASK_INFLATE_MIN_PX = 2

    // A kana-only line thinner than this × the cluster's median line is furigana.
    private const val FURIGANA_THICKNESS_RATIO = 0.6f

    // Cross-read detection: the column must be read vertically by ML Kit
    // (angle), and the sideways line must cover this fraction of its width
    // while sitting this deep inside its height.
    private const val CROSS_READ_ANGLE = 45f
    private const val CROSS_READ_SPAN = 0.6f

    // Clusters whose boxes overlap by this fraction of the smaller one are one bubble.
    private const val CLUSTER_OVERLAP_MERGE = 0.3f

    // Max landscape-widen for a vertical bubble's render box (× its own width).
    // Higher = roomier English but more spill past a narrow bubble; lower =
    // text stays tighter to the bubble. 3× balances readability vs overflow.
    private const val MAX_VERTICAL_WIDEN = 3f
    private const val MERGE_GAP_RATIO = 1.2f
    private const val MAX_GAP_RATIO = 3f
    private const val OVERLAP_RATIO = 0.4f

    /** Sentinel for "auto-detect source language". */
    const val SOURCE_AUTO = "auto"

    /** Source languages the OCR/translate pipeline supports, for the picker UI. */
    val SUPPORTED_SOURCE_LANGS = listOf(
        TranslateLanguage.JAPANESE,
        TranslateLanguage.KOREAN,
        TranslateLanguage.CHINESE,
    )
}
