package eu.kanade.tachiyomi.core.translate

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow

/**
 * Abstraction over the actual text-to-text translation step.
 *
 * Implementations may be online (e.g. ML Kit's on-device models that download
 * on first use) or, eventually, larger offline models like OPUS-MT or NLLB
 * loaded via ONNX Runtime. The provider owns its own model lifecycle,
 * download progress, and per-language state.
 *
 * Language codes are BCP-47 style two-letter ISO 639-1 codes ("ja", "ko",
 * "zh", "en"), matching `com.google.mlkit.nl.translate.TranslateLanguage`.
 */
interface TranslationProvider {
    /** Stable identifier used for persistence and logging. */
    val id: String

    /** User-facing label shown in the model selection UI. */
    val displayName: String

    /**
     * True if the provider downloads models on demand inside [translate] (ML
     * Kit). False for providers whose (large) models the user must download
     * explicitly first (OPUS) — the engine uses this to warn when a model is
     * missing rather than silently failing.
     */
    val autoDownloads: Boolean get() = false

    /**
     * Source languages this provider offers downloadable models for (the
     * target is assumed to be English). Drives the per-language rows in the
     * model-management screen. Empty means the provider has nothing the user
     * can download/manage (e.g. an unimplemented stub, or a single bundled
     * multilingual model).
     */
    val supportedSources: List<String>

    /** Target languages this provider can translate into. */
    val supportedTargets: List<String> get() = listOf("en")

    /** True when a single model serves every source language. */
    val hasSharedModel: Boolean get() = false

    /** True when the model copies romanized honorifics written into the source but drops sentinels. */
    val keepsRomanizedWords: Boolean get() = false

    /** True when the provider can use a per-series character list to pick the right pronouns. */
    val usesCharacters: Boolean get() = false

    /**
     * Largest chunk of text, in characters, that should be handed to
     * [translate] in one call. Used by [TextChunker] when splitting long input
     * such as a series description.
     *
     * Bigger is better for quality — the model sees more context — so this
     * should be as large as the implementation genuinely tolerates. The default
     * is sized for the ONNX-backed providers, whose decode loop stops after a
     * fixed number of output tokens: feeding them more than they can express in
     * that budget truncates the result mid-sentence.
     */
    val maxInputChars: Int get() = TextChunker.DEFAULT_MAX_CHARS

    /** Bind the provider to an application context before use. Default no-op. */
    fun bind(context: Context) {}

    /**
     * Observable state for a specific source→target pair. The UI binds to
     * this to render download progress and "Ready" / "Not installed" states.
     */
    fun stateFor(source: String, target: String): StateFlow<ModelState>

    /**
     * Delete the downloaded model for [source]→[target] and reset its
     * [stateFor] to [ModelState.NotInstalled]. No-op if nothing is installed
     * or the pair isn't supported. Default no-op for providers without
     * user-managed storage.
     */
    suspend fun deleteModel(source: String, target: String) {}

    /**
     * Re-synchronize each supported pair's [stateFor] with what is actually
     * present on disk / downloaded. Called when the management UI opens so it
     * reflects models installed in a previous session. Must not clobber a
     * pair that is mid-download. Default no-op.
     */
    suspend fun refreshInstalledState(target: String) {}

    /**
     * Total bytes this provider's downloaded models occupy on disk, or 0 when
     * unknown (e.g. ML Kit, whose storage is managed opaquely). Used for the
     * "Clear translation models" storage readout. Default 0.
     */
    suspend fun storageBytes(): Long = 0L

    /** Delete every downloaded model for this provider and reset states. */
    suspend fun clearAll() {}

    /**
     * Trigger model acquisition for the given pair if it is not already
     * [ModelState.Ready]. Suspends until ready or throws on failure.
     * Safe to call multiple times concurrently.
     */
    suspend fun ensureModel(source: String, target: String)

    /**
     * Translate [text] from [source] to [target]. Implementations must
     * call [ensureModel] internally if the model is not ready.
     */
    suspend fun translate(text: String, source: String, target: String): String

    /**
     * Translate one page's bubbles, given in reading order, returning the same
     * size and order. A text that fails to translate comes back unchanged.
     *
     * @param keepHonorifics the texts hold romanized honorifics and genre terms that should stay.
     */
    suspend fun translateAll(
        texts: List<String>,
        source: String,
        target: String,
        keepHonorifics: Boolean,
        characters: List<SeriesCharacter> = emptyList(),
    ): List<String> {
        return coroutineScope {
            texts.map { text ->
                async {
                    runCatching { translate(text, source, target) }.getOrElse { error ->
                        if (error is CancellationException) throw error
                        Log.w("TranslationProvider", "translateAll failed: ${error.message}")
                        text
                    }
                }
            }.map { it.await() }
        }
    }
}

sealed class ModelState {
    object NotInstalled : ModelState()

    /** [progress] in 0f..1f, or -1f when total size is unknown. */
    data class Downloading(val progress: Float) : ModelState()
    object Ready : ModelState()
    data class Failed(val error: Throwable) : ModelState()
}
