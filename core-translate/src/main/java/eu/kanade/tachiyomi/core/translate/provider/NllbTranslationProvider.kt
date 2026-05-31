package eu.kanade.tachiyomi.core.translate.provider

import eu.kanade.tachiyomi.core.translate.ModelState
import eu.kanade.tachiyomi.core.translate.TranslationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Stub. NLLB-200 (Meta) is a single ~600 MB multilingual model that
 * handles all CJK→EN pairs at once. Higher quality than ML Kit, ~8×
 * slower than OPUS-MT per bubble, ~1 GB RAM during inference. Best on
 * flagship phones.
 *
 * Implementation deferred — see project plan. Until then this provider
 * advertises every pair as [ModelState.NotInstalled] and refuses to translate.
 */
class NllbTranslationProvider : TranslationProvider {

    override val id: String = ID
    override val displayName: String = "NLLB-200 (not installed)"

    // Single bundled multilingual model (when implemented); nothing to manage
    // per-language, so the management screen shows no rows for this provider.
    override val supportedSources: List<String> = emptyList()

    private val notInstalled: StateFlow<ModelState> =
        MutableStateFlow<ModelState>(ModelState.NotInstalled).asStateFlow()

    override fun stateFor(source: String, target: String): StateFlow<ModelState> = notInstalled

    override suspend fun ensureModel(source: String, target: String) {
        throw NotImplementedError("NLLB-200 provider is not implemented yet")
    }

    override suspend fun translate(text: String, source: String, target: String): String {
        throw NotImplementedError("NLLB-200 provider is not implemented yet")
    }

    companion object {
        const val ID = "nllb"
    }
}
