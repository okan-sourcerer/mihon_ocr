package eu.kanade.domain.manga.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.core.translate.SourceScript
import eu.kanade.tachiyomi.core.translate.TextChunker
import eu.kanade.tachiyomi.core.translate.TranslationEngine
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaTranslation
import tachiyomi.domain.manga.repository.MangaRepository

/**
 * Translates a series' title and description and caches the result.
 *
 * Unlike the reader's pipeline there is no OCR step — the text is already text —
 * so this only needs script detection, the active [TranslationEngine] provider,
 * and [TextChunker] to keep long, markdown-ish descriptions inside the provider's
 * input limits.
 *
 * The originals are never modified; the translation is stored alongside them (see
 * [MangaTranslation]) so the detail screen can show both.
 */
@Inject
class TranslateMangaInfo(
    private val mangaRepository: MangaRepository,
) {

    sealed interface Result {
        /** No text in a language the active provider can translate. */
        data object NotTranslatable : Result

        /** The provider needs [sourceLang]→target downloaded first. */
        data class ModelRequired(val sourceLang: String) : Result

        data class Success(val translation: MangaTranslation) : Result

        data class Failed(val error: Throwable) : Result
    }

    /**
     * True if [manga] has any text the active provider could translate.
     *
     * [sourceHint] should be the source's own language; it only breaks the
     * Japanese/Chinese tie for Han-only text (see [SourceScript.detect]). Script
     * detection is what decides — a series from a Japanese source whose title is
     * already romanized has nothing to translate.
     */
    fun canTranslate(manga: Manga, sourceHint: String? = null): Boolean =
        detectSourceLang(manga, sourceHint) != null

    /** The `provider:target` identity translations are currently produced under. */
    fun currentConfig(): String =
        MangaTranslation.configOf(TranslationEngine.activeProvider.value.id, TARGET_LANG)

    /**
     * True if [manga] has a cached translation that no longer matches its current
     * text, provider, or target language.
     */
    fun isStale(manga: Manga): Boolean {
        val translation = manga.translation ?: return false
        val config = currentConfig()
        return translation.isTitleStale(manga.title, config) ||
            translation.isDescriptionStale(manga.description, config)
    }

    /**
     * Translate [manga]'s title and description, persisting the result.
     *
     * Returns the cached translation untouched when it is still fresh, unless
     * [force] is set. Never throws — failures come back as [Result.Failed].
     */
    suspend fun await(manga: Manga, sourceHint: String? = null, force: Boolean = false): Result {
        val config = currentConfig()
        val cached = manga.translation
        if (!force && cached != null && !cached.isEmpty && !isStale(manga)) {
            return Result.Success(cached)
        }

        val sourceLang = detectSourceLang(manga, sourceHint) ?: return Result.NotTranslatable

        // Bail before translating if the provider can't yet serve this pair, so
        // the caller can prompt for the download instead of failing silently.
        if (TranslationEngine.needsDownload(sourceLang, TARGET_LANG)) {
            return Result.ModelRequired(sourceLang)
        }

        return try {
            val translatedTitle = translateField(manga.title, sourceLang)
            val translatedDescription = translateField(manga.description, sourceLang)

            if (translatedTitle == null && translatedDescription == null) {
                // The provider echoed the input for everything translatable —
                // storing that would just render a duplicate of the original.
                return Result.NotTranslatable
            }

            val translation = MangaTranslation(
                title = translatedTitle,
                description = translatedDescription,
                titleHash = MangaTranslation.hashOf(manga.title),
                descriptionHash = MangaTranslation.hashOf(manga.description),
                config = config,
            )
            mangaRepository.updateTranslation(manga.id, translation)
            Result.Success(translation)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to translate info for manga ${manga.id}" }
            Result.Failed(e)
        }
    }

    /** Discard any stored translation for [mangaId]. */
    suspend fun clear(mangaId: Long) {
        mangaRepository.updateTranslation(mangaId, null)
    }

    /**
     * Translate one field, or null when there was nothing to do — no source
     * script, or the provider handed back what we gave it. Returning null keeps
     * a redundant copy of the original out of the cache.
     */
    private suspend fun translateField(text: String?, sourceLang: String): String? {
        if (text.isNullOrBlank() || !SourceScript.containsSourceScript(text)) return null
        // Chunk to what the active provider actually tolerates rather than a fixed
        // size — over-splitting costs quality, since each chunk is translated
        // without the context of the ones around it.
        val maxChars = TranslationEngine.activeProvider.value.maxInputChars
        val translated = TextChunker.translate(text, maxChars) { chunk ->
            TranslationEngine.translateText(chunk, sourceLang, TARGET_LANG)
        }
        if (translated.isBlank() || translated.trim() == text.trim()) return null
        return translated
    }

    /**
     * Source language for whichever of title/description carries translatable
     * script, or null if neither does or the active provider can't handle it.
     */
    private fun detectSourceLang(manga: Manga, sourceHint: String?): String? {
        val hint = sourceHint?.substringBefore('-')?.lowercase()
        val detected = SourceScript.detect(manga.title, hint)
            ?: manga.description?.let { SourceScript.detect(it, hint) }
            ?: return null

        // Provider-driven so widening a provider's language list automatically
        // widens this feature. An empty list means the provider exposes nothing
        // user-manageable, so fall back to what the pipeline supports overall.
        val provider = TranslationEngine.activeProvider.value
        val supported = provider.supportedSources.ifEmpty { TranslationEngine.SUPPORTED_SOURCE_LANGS }
        return detected.takeIf { it in supported }
    }

    private companion object {
        /** Matches the reader's target language. */
        const val TARGET_LANG = "en"
    }
}
