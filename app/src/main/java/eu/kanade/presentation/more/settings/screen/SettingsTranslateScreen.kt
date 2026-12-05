package eu.kanade.presentation.more.settings.screen

import androidx.compose.foundation.layout.Column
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
import eu.kanade.tachiyomi.core.translate.TranslationProvider
import eu.kanade.tachiyomi.core.translate.ocr.OcrEngineInfo
import eu.kanade.tachiyomi.core.translate.ocr.RecognizerInfo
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

@Serializable
data object SettingsTranslateScreen : SearchableSettings {

    private const val TARGET = "en"

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.translate_settings_title

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val readerPref = remember { context.appGraph.readerPreferences }
        val providers = TranslationEngine.availableProviders

        // Reconcile each provider's + recognizer's state with what's actually
        // installed when the screen opens (e.g. downloaded in a prior session).
        LaunchedEffect(Unit) {
            providers.forEach { runCatching { it.refreshInstalledState(TARGET) } }
            TranslationEngine.availableRecognizers.forEach {
                runCatching { TranslationEngine.refreshRecognizerState(it.id) }
            }
        }

        val activeModel = Preference.PreferenceItem.ListPreference(
            preference = readerPref.translateProviderId,
            entries = providers.associate { it.id to it.displayName }.toImmutableMap(),
            title = stringResource(MR.strings.translate_pref_active_model),
            onValueChanged = { id ->
                TranslationEngine.setActiveProvider(id)
                true
            },
        )

        val detector = Preference.PreferenceItem.ListPreference(
            preference = readerPref.translateDetectorId,
            entries = TranslationEngine.availableOcrEngines
                .associate { it.id to it.displayName }
                .toImmutableMap(),
            title = stringResource(MR.strings.translate_pref_detector),
            onValueChanged = { id ->
                TranslationEngine.setActiveOcr(id)
                true
            },
        )

        val recognizer = Preference.PreferenceItem.ListPreference(
            preference = readerPref.translateRecognizerId,
            entries = TranslationEngine.availableRecognizers
                .associate { it.id to it.displayName }
                .toImmutableMap(),
            title = stringResource(MR.strings.translate_pref_recognizer),
            onValueChanged = { id ->
                TranslationEngine.setActiveRecognizer(id)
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

        val providerGroups = providers.map { provider ->
            val hint = providerHint(provider.id)
            val items = buildList<Preference.PreferenceItem<out Any, out Any>> {
                // A short description with the approximate model size.
                if (hint != null) {
                    add(
                        Preference.PreferenceItem.CustomPreference(title = "") {
                            ProviderDescription(hint)
                        },
                    )
                }
                if (provider.supportedSources.isEmpty()) {
                    add(
                        Preference.PreferenceItem.InfoPreference(
                            stringResource(MR.strings.translate_provider_no_models),
                        ),
                    )
                } else {
                    provider.supportedSources.forEach { source ->
                        add(
                            Preference.PreferenceItem.CustomPreference(title = source) {
                                ModelRow(provider, source)
                            },
                        )
                    }
                }
            }
            Preference.PreferenceGroup(
                title = provider.displayName,
                preferenceItems = items.toImmutableList(),
            )
        }

        // A manage (download/delete) group for each OCR engine that has a model.
        val detectorGroups = TranslationEngine.availableOcrEngines
            .filter { it.downloadable }
            .map { engine ->
                Preference.PreferenceGroup(
                    title = engine.displayName,
                    preferenceItems = persistentListOf(
                        Preference.PreferenceItem.CustomPreference(title = engine.id) {
                            OcrModelRow(engine)
                        },
                    ),
                )
            }

        // A manage (download/delete) group per downloadable recognizer (Paddle),
        // with one row per supported source language.
        val recognizerGroups = TranslationEngine.availableRecognizers
            .filter { it.downloadable }
            .map { rec ->
                Preference.PreferenceGroup(
                    title = rec.displayName,
                    preferenceItems = TranslationEngine.recognizerSupportedLangs(rec.id)
                        .map { source ->
                            Preference.PreferenceItem.CustomPreference(title = source) {
                                RecognizerModelRow(rec, source)
                            } as Preference.PreferenceItem<out Any, out Any>
                        }
                        .toImmutableList(),
                )
            }

        return listOf(activeModel, detector, recognizer, keepHonorifics, autoTranslateInfo) +
            detectorGroups + recognizerGroups + providerGroups
    }

    @Composable
    private fun RecognizerModelRow(recognizer: RecognizerInfo, source: String) {
        val scope = rememberCoroutineScope()
        val state by TranslationEngine.recognizerModelState(recognizer.id, source).collectAsState()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = langName(source), style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = statusLabel(state, source),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state is ModelState.Failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            when (val s = state) {
                is ModelState.Downloading -> {
                    if (s.progress in 0f..1f) {
                        LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.width(96.dp))
                    } else {
                        LinearProgressIndicator(modifier = Modifier.width(96.dp))
                    }
                }
                ModelState.Ready -> {
                    IconButton(onClick = {
                        scope.launch {
                            runCatching { TranslationEngine.deleteRecognizerModel(recognizer.id, source) }
                        }
                    }) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Delete,
                            contentDescription = stringResource(MR.strings.action_delete),
                        )
                    }
                }
                else -> {
                    IconButton(onClick = {
                        scope.launch {
                            runCatching { TranslationEngine.ensureRecognizerModel(recognizer.id, source) }
                        }
                    }) {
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
    private fun OcrModelRow(engine: OcrEngineInfo) {
        val scope = rememberCoroutineScope()
        val state by TranslationEngine.ocrModelState(engine.id).collectAsState()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = engine.displayName, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = ocrStatusLabel(state, engine.displayName),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state is ModelState.Failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            when (val s = state) {
                is ModelState.Downloading -> {
                    if (s.progress in 0f..1f) {
                        LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.width(96.dp))
                    } else {
                        LinearProgressIndicator(modifier = Modifier.width(96.dp))
                    }
                }
                ModelState.Ready -> {
                    IconButton(onClick = {
                        scope.launch { runCatching { TranslationEngine.deleteOcrModel(engine.id) } }
                    }) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Delete,
                            contentDescription = stringResource(MR.strings.action_delete),
                        )
                    }
                }
                else -> {
                    IconButton(onClick = {
                        scope.launch { runCatching { TranslationEngine.ensureOcrModel(engine.id) } }
                    }) {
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
    private fun ocrStatusLabel(state: ModelState, name: String): String = when (state) {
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
    private fun ProviderDescription(text: String) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }

    @Composable
    private fun providerHint(id: String): String? = when (id) {
        "mlkit" -> stringResource(MR.strings.translate_provider_hint_mlkit)
        "opus" -> stringResource(MR.strings.translate_provider_hint_opus)
        "opus-light" -> stringResource(MR.strings.translate_provider_hint_opus_light)
        "nllb" -> stringResource(MR.strings.translate_provider_hint_nllb)
        else -> null
    }

    @Composable
    private fun ModelRow(provider: TranslationProvider, source: String) {
        val scope = rememberCoroutineScope()
        val state by provider.stateFor(source, TARGET).collectAsState()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = langName(source), style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = statusLabel(state, source),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state is ModelState.Failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            when (val s = state) {
                is ModelState.Downloading -> {
                    if (s.progress in 0f..1f) {
                        LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.width(96.dp))
                    } else {
                        LinearProgressIndicator(modifier = Modifier.width(96.dp))
                    }
                }
                ModelState.Ready -> {
                    IconButton(
                        onClick = { scope.launch { runCatching { provider.deleteModel(source, TARGET) } } },
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Delete,
                            contentDescription = stringResource(MR.strings.action_delete),
                        )
                    }
                }
                // NotInstalled or Failed → offer (re)download.
                else -> {
                    IconButton(
                        onClick = { scope.launch { runCatching { provider.ensureModel(source, TARGET) } } },
                    ) {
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
    private fun statusLabel(state: ModelState, source: String): String = when (state) {
        ModelState.NotInstalled -> stringResource(MR.strings.translate_status_not_installed)
        is ModelState.Downloading ->
            if (state.progress in 0f..1f) {
                "${(state.progress * 100).toInt()}%"
            } else {
                stringResource(MR.strings.translate_action_downloading)
            }
        ModelState.Ready -> stringResource(MR.strings.translate_status_ready)
        is ModelState.Failed -> stringResource(MR.strings.translate_status_failed, langName(source))
    }

    @Composable
    private fun langName(code: String): String = when (code) {
        "ja" -> stringResource(MR.strings.translate_lang_japanese)
        "ko" -> stringResource(MR.strings.translate_lang_korean)
        "zh" -> stringResource(MR.strings.translate_lang_chinese)
        else -> code.uppercase()
    }
}
