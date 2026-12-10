package eu.kanade.presentation.more.settings.screen

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.core.translate.ModelState
import eu.kanade.tachiyomi.core.translate.TranslationEngine
import eu.kanade.tachiyomi.core.translate.ocr.OcrEngineInfo
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.Download
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import java.text.Collator
import java.util.Locale
import tachiyomi.presentation.core.util.collectAsState as collectPreferenceAsState

@Serializable
data object SettingsTranslateScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.translate_settings_title

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val readerPref = remember { context.appGraph.readerPreferences }
        val target by readerPref.translateTarget.collectPreferenceAsState()

        // Reconcile model states with what's actually installed when the screen
        // opens (e.g. downloaded in a prior session).
        LaunchedEffect(target) {
            TranslationEngine.availableProviders.forEach { runCatching { it.refreshInstalledState(target) } }
            TranslationEngine.refreshRecognizerStates()
        }

        val languageGroups = TranslationEngine.SUPPORTED_SOURCE_LANGS.map { lang ->
            languageGroup(readerPref, lang, target)
        }

        val keepHonorifics = Preference.PreferenceItem.SwitchPreference(
            preference = readerPref.translateKeepHonorifics,
            title = stringResource(MR.strings.translate_pref_keep_honorifics),
            subtitle = stringResource(MR.strings.translate_pref_keep_honorifics_summary),
            onValueChanged = { enabled ->
                TranslationEngine.setKeepHonorifics(enabled)
                true
            },
        )

        val autoTranslateInfo = Preference.PreferenceItem.SwitchPreference(
            preference = readerPref.translateInfoAuto,
            title = stringResource(MR.strings.translate_pref_info_auto),
            subtitle = stringResource(MR.strings.translate_pref_info_auto_summary),
        )

        // The detector model is shared by every language whose text reader uses it,
        // so it is managed here rather than deleted with one language.
        val detectorRows = TranslationEngine.availableOcrEngines
            .filter { it.downloadable }
            .map { engine ->
                Preference.PreferenceItem.CustomPreference(title = engine.id) {
                    OcrModelRow(engine)
                }
            }

        val translateTargetPref = Preference.PreferenceItem.ListPreference(
            preference = readerPref.translateTarget,
            entries = TranslationEngine.targetLanguages
                .map { it to targetLanguageName(it) }
                .sortedWith(compareBy(Collator.getInstance(Locale.getDefault())) { it.second })
                .toMap()
                .toImmutableMap(),
            title = stringResource(MR.strings.translate_pref_target),
            onValueChanged = { code ->
                readerPref.setTranslateTarget(code)
                true
            },
        )

        val sharedGroup = Preference.PreferenceGroup(
            title = stringResource(MR.strings.translate_group_all_languages),
            preferenceItems = (listOf(translateTargetPref) + detectorRows + keepHonorifics + autoTranslateInfo)
                .toImmutableList(),
        )

        return listOf(sharedGroup) + languageGroups
    }

    @Composable
    private fun languageGroup(readerPref: ReaderPreferences, lang: String, target: String): Preference.PreferenceGroup {
        val textReaderPref = remember(lang) { readerPref.translateTextReader(lang) }
        val providerPref = remember(lang) { readerPref.translateProvider(lang) }

        val textReader = Preference.PreferenceItem.ListPreference(
            preference = textReaderPref,
            entries = TranslationEngine.textReadersFor(lang)
                .associate { it.id to it.displayName }
                .toImmutableMap(),
            title = stringResource(MR.strings.translate_pref_text_reader),
            onValueChanged = { id ->
                TranslationEngine.setTextReader(lang, id)
                true
            },
        )

        val providerHints = TranslationEngine.providersFor(lang).associate { it.id to providerHint(it.id) }
        val translator = Preference.PreferenceItem.ListPreference(
            preference = providerPref,
            entries = TranslationEngine.providersFor(lang)
                .associate { it.id to it.displayName }
                .toImmutableMap(),
            title = stringResource(MR.strings.translate_pref_translator),
            subtitleProvider = { id, entries ->
                listOfNotNull(entries[id], providerHints[id]).joinToString(" · ")
            },
            onValueChanged = { id ->
                TranslationEngine.setProvider(lang, id)
                true
            },
        )

        val models = Preference.PreferenceItem.CustomPreference(title = "models_$lang") {
            val textReaderId by textReaderPref.collectPreferenceAsState()
            val providerId by providerPref.collectPreferenceAsState()
            LanguageModelRow(lang, target, choiceKey = textReaderId to providerId to target)
        }

        return Preference.PreferenceGroup(
            title = langName(lang),
            preferenceItems = persistentListOf(textReader, translator, models),
        )
    }

    /**
     * Download state of everything [lang]'s text reader and translator need.
     * [choiceKey] changes whenever either choice does, so the state is rebuilt.
     */
    @Composable
    private fun LanguageModelRow(lang: String, target: String, choiceKey: Any) {
        val scope = rememberCoroutineScope()
        val stateFlow = remember(choiceKey) { TranslationEngine.languageState(lang, target) }
        val state by stateFlow.collectAsState(initial = ModelState.NotInstalled)

        ModelRow(
            label = statusLabel(state, langName(lang)),
            state = state,
            onDownload = { scope.launch { runCatching { TranslationEngine.ensureLanguage(lang, target) } } },
            onDelete = { scope.launch { TranslationEngine.deleteLanguage(lang, target) } },
        )
    }

    @Composable
    private fun OcrModelRow(engine: OcrEngineInfo) {
        val scope = rememberCoroutineScope()
        val state by TranslationEngine.ocrModelState(engine.id).collectAsState()

        ModelRow(
            label = "${engine.displayName}: ${statusLabel(state, engine.displayName)}",
            state = state,
            onDownload = { scope.launch { runCatching { TranslationEngine.ensureOcrModel(engine.id) } } },
            onDelete = { scope.launch { runCatching { TranslationEngine.deleteOcrModel(engine.id) } } },
        )
    }

    @Composable
    private fun ModelRow(label: String, state: ModelState, onDownload: () -> Unit, onDelete: () -> Unit) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (state is ModelState.Failed) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.weight(1f),
            )
            when (state) {
                is ModelState.Downloading -> {
                    if (state.progress in 0f..1f) {
                        LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.width(96.dp))
                    } else {
                        LinearProgressIndicator(modifier = Modifier.width(96.dp))
                    }
                }
                ModelState.Ready -> {
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Delete,
                            contentDescription = stringResource(MR.strings.action_delete),
                        )
                    }
                }
                // NotInstalled or Failed → offer (re)download.
                else -> {
                    IconButton(onClick = onDownload) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Download,
                            contentDescription = stringResource(MR.strings.action_download),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun statusLabel(state: ModelState, name: String): String = when (state) {
        ModelState.NotInstalled -> stringResource(MR.strings.translate_status_not_installed)
        is ModelState.Downloading ->
            if (state.progress in 0f..1f) {
                "${(state.progress * 100).toInt()}%"
            } else {
                stringResource(MR.strings.translate_action_downloading)
            }
        ModelState.Ready -> stringResource(MR.strings.translate_status_ready)
        is ModelState.Failed -> stringResource(MR.strings.translate_status_failed, name)
    }

    @Composable
    private fun providerHint(id: String): String? = when (id) {
        "mlkit" -> stringResource(MR.strings.translate_provider_hint_mlkit)
        "opus" -> stringResource(MR.strings.translate_provider_hint_opus)
        "opus-light" -> stringResource(MR.strings.translate_provider_hint_opus_light)
        "translategemma" -> stringResource(MR.strings.translate_provider_hint_translategemma)
        else -> null
    }

    private fun targetLanguageName(code: String): String =
        Locale.forLanguageTag(code).getDisplayLanguage(Locale.getDefault())
            .replaceFirstChar { it.uppercase() }

    @Composable
    private fun langName(code: String): String = when (code) {
        "ja" -> stringResource(MR.strings.translate_lang_japanese)
        "ko" -> stringResource(MR.strings.translate_lang_korean)
        "zh" -> stringResource(MR.strings.translate_lang_chinese)
        else -> code.uppercase()
    }
}
