package eu.kanade.presentation.more.settings.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.core.translate.ModelState
import eu.kanade.tachiyomi.core.translate.TranslationEngine
import eu.kanade.tachiyomi.core.translate.TranslationProvider
import eu.kanade.tachiyomi.core.translate.ocr.OcrEngineInfo
import eu.kanade.tachiyomi.core.translate.ocr.TextReader
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.flow.StateFlow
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
        val uriHandler = LocalUriHandler.current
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

        val guidePref = Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.translate_guide_title),
            subtitle = stringResource(MR.strings.translate_guide_summary),
            onClick = { uriHandler.openUri(TRANSLATION_GUIDE_URL) },
        )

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

        val generalGroup = Preference.PreferenceGroup(
            title = stringResource(MR.strings.translate_group_general),
            preferenceItems = persistentListOf(guidePref, translateTargetPref, keepHonorifics, autoTranslateInfo),
        )

        val sharedGroup = Preference.PreferenceGroup(
            title = stringResource(MR.strings.translate_group_shared_models),
            preferenceItems = sharedModelItems(target),
        )

        return listOf(generalGroup) + languageGroups + sharedGroup
    }

    @Composable
    private fun sharedModelItems(target: String): ImmutableList<Preference.PreferenceItem<out Any, out Any>> {
        val detectorRows = TranslationEngine.availableOcrEngines
            .filter { it.downloadable }
            .map { engine ->
                Preference.PreferenceItem.CustomPreference(title = engine.id) {
                    SharedModelRow(
                        name = engine.displayName,
                        hint = stringResource(MR.strings.translate_detector_hint),
                        state = TranslationEngine.ocrModelState(engine.id),
                        onDownload = { runCatching { TranslationEngine.ensureOcrModel(engine.id) } },
                        onDelete = { runCatching { TranslationEngine.deleteOcrModel(engine.id) } },
                    )
                }
            }
        val gemmaProvider = TranslationEngine.sharedProvider
        val gemmaRows = if (gemmaProvider.supportedSources.isEmpty()) {
            listOf(
                Preference.PreferenceItem.InfoPreference(stringResource(MR.strings.translate_gemma_unavailable)),
            )
        } else {
            listOf(
                Preference.PreferenceItem.CustomPreference(title = gemmaProvider.id) {
                    val source = gemmaProvider.supportedSources.first()
                    val stateFlow = remember(target) { gemmaProvider.stateFor(source, target) }
                    SharedModelRow(
                        name = gemmaProvider.displayName,
                        hint = stringResource(MR.strings.translate_gemma_row_hint),
                        state = stateFlow,
                        onDownload = { gemmaProvider.ensureModel(source, target) },
                        onDelete = { gemmaProvider.clearAll() },
                    )
                },
            )
        }
        return (detectorRows + gemmaRows).toImmutableList()
    }

    @Composable
    private fun languageGroup(readerPref: ReaderPreferences, lang: String, target: String): Preference.PreferenceGroup {
        val textReaderPref = remember(lang) { readerPref.translateTextReader(lang) }
        val providerPref = remember(lang) { readerPref.translateProvider(lang) }

        val textReaders = TranslationEngine.textReadersFor(lang)
        val textReaderNames = textReaders.associate { it.id to it.displayName }
        val textReaderHints = textReaders.associate { it.id to readerHint(it.id) }
        val textReader = Preference.PreferenceItem.ListPreference(
            preference = textReaderPref,
            entries = textReaders
                .associate { it.id to choiceLabel(textReaderNames.getValue(it.id), textReaderHints[it.id]) }
                .toImmutableMap(),
            title = stringResource(MR.strings.translate_pref_text_reader),
            subtitleProvider = { id, _ ->
                listOfNotNull(textReaderNames[id], textReaderHints[id]).joinToString(" · ")
            },
            onValueChanged = { id ->
                TranslationEngine.setTextReader(lang, id)
                true
            },
        )

        val providers = TranslationEngine.providersFor(lang)
        val providerNames = providers.associate { it.id to it.displayName }
        val providerHints = providers.associate { it.id to providerHint(it.id) }
        val translator = Preference.PreferenceItem.ListPreference(
            preference = providerPref,
            entries = providers
                .associate { it.id to choiceLabel(providerNames.getValue(it.id), providerHints[it.id]) }
                .toImmutableMap(),
            title = stringResource(MR.strings.translate_pref_translator),
            subtitleProvider = { id, _ ->
                listOfNotNull(providerNames[id], providerHints[id]).joinToString(" · ")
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
    private fun SharedModelRow(
        name: String,
        hint: String,
        state: StateFlow<ModelState>,
        onDownload: suspend () -> Unit,
        onDelete: suspend () -> Unit,
    ) {
        val scope = rememberCoroutineScope()
        val current by state.collectAsState()
        var confirmDelete by remember { mutableStateOf(false) }

        ModelRow(
            label = "$name: ${statusLabel(current, name)}",
            hint = hint,
            state = current,
            onDownload = { scope.launch { runCatching { onDownload() } } },
            onDelete = { confirmDelete = true },
        )
        if (confirmDelete) {
            DeleteModelDialog(
                name = name,
                onConfirm = {
                    confirmDelete = false
                    scope.launch { runCatching { onDelete() } }
                },
                onDismiss = { confirmDelete = false },
            )
        }
    }

    @Composable
    private fun DeleteModelDialog(name: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(MR.strings.translate_delete_model_title, name)) },
            text = { Text(stringResource(MR.strings.translate_delete_model_body)) },
            confirmButton = {
                TextButton(onClick = onConfirm) {
                    Text(stringResource(MR.strings.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
        )
    }

    @Composable
    private fun ModelRow(
        label: String,
        state: ModelState,
        onDownload: () -> Unit,
        onDelete: () -> Unit,
        hint: String? = null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (state is ModelState.Failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                if (hint != null) {
                    Text(
                        text = hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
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
    private fun choiceLabel(name: String, explanation: String?): String =
        if (explanation == null) name else "$name\n$explanation"

    @Composable
    private fun readerHint(id: String): String? = when (id) {
        TextReader.MLKIT.id -> stringResource(MR.strings.translate_reader_hint_mlkit)
        TextReader.CTD_MLKIT.id -> stringResource(MR.strings.translate_reader_hint_ctd_mlkit)
        TextReader.CTD_PADDLE.id -> stringResource(MR.strings.translate_reader_hint_ctd_paddle)
        else -> null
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

    private const val TRANSLATION_GUIDE_URL = "https://github.com/okan-sourcerer/mihon_ocr#translation-guide"
}
