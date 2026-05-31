package eu.kanade.tachiyomi.ui.reader.overlay

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.core.translate.ModelState
import eu.kanade.tachiyomi.core.translate.TranslationEngine
import eu.kanade.tachiyomi.core.translate.TranslationProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * One-time confirmation dialog shown the first time the user enables
 * translation. ML Kit translation models are ~30 MB per language pair; for
 * the three supported sources (JP/KO/ZH → EN) that's ~90 MB total. We get
 * the user's consent before pulling that down silently.
 *
 * Lifecycle:
 *   - [visible] controlled by caller (typically the ReaderActivity).
 *   - On confirm: triggers downloads, shows progress, marks consent, then
 *     calls [onConfirmed].
 *   - On cancel: calls [onDismissed] (caller should also flip translate off).
 */
@Composable
fun TranslationDownloadDialog(
    visible: Boolean,
    onConfirmed: () -> Unit,
    onDismissed: () -> Unit,
) {
    if (!visible) return

    val provider = TranslationEngine.activeProvider.collectAsState().value
    var downloading by remember { mutableStateOf(false) }
    val target = LANG_ENGLISH
    val sources = remember { listOf(LANG_JAPANESE, LANG_KOREAN, LANG_CHINESE) }

    AlertDialog(
        onDismissRequest = {
            // Don't allow dismiss-on-tap-outside during download.
            if (!downloading) onDismissed()
        },
        title = { Text(stringResource(MR.strings.translate_download_dialog_title)) },
        text = {
            if (!downloading) {
                Text(stringResource(MR.strings.translate_download_dialog_body))
            } else {
                DownloadProgressColumn(provider = provider, sources = sources, target = target)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !downloading,
                onClick = { downloading = true },
            ) {
                Text(
                    stringResource(
                        if (downloading) {
                            MR.strings.translate_action_downloading
                        } else {
                            MR.strings.translate_action_download
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                enabled = !downloading,
                onClick = onDismissed,
            ) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )

    if (downloading) {
        LaunchedEffect(provider.id) {
            coroutineScope {
                sources.map { src ->
                    async { runCatching { provider.ensureModel(src, target) } }
                }.awaitAll()
            }
            onConfirmed()
        }
    }
}

private const val LANG_ENGLISH = "en"
private const val LANG_JAPANESE = "ja"
private const val LANG_KOREAN = "ko"
private const val LANG_CHINESE = "zh"

@Composable
private fun DownloadProgressColumn(
    provider: TranslationProvider,
    sources: List<String>,
    target: String,
) {
    // Combine the per-language state flows so progress updates per row.
    val statesFlow = remember(provider.id) {
        combine(sources.map { provider.stateFor(it, target) }) { it.toList() }
    }
    val states by statesFlow.collectAsState(initial = sources.map { ModelState.NotInstalled })

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        sources.forEachIndexed { i, src ->
            DownloadRow(label = displayName(src), state = states.getOrNull(i) ?: ModelState.NotInstalled)
        }
    }
}

@Composable
private fun DownloadRow(label: String, state: ModelState) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // The flexible element takes a weight(1f) so the trailing status sits
        // at the row's end on the same line. A fill-width Spacer here would eat
        // all remaining width and push the trailing "Ready"/spinner to wrap.
        when (state) {
            is ModelState.Ready -> {
                Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text(
                    text = stringResource(MR.strings.translate_status_ready),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            is ModelState.Downloading -> {
                Text(text = label, style = MaterialTheme.typography.bodyMedium)
                if (state.progress in 0f..1f) {
                    LinearProgressIndicator(
                        progress = { state.progress },
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.weight(1f))
                }
            }
            is ModelState.Failed -> {
                Text(
                    text = stringResource(MR.strings.translate_status_failed, label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
            }
            ModelState.NotInstalled -> {
                Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            }
        }
    }
}

@Composable
private fun displayName(lang: String): String = when (lang) {
    LANG_JAPANESE -> stringResource(MR.strings.translate_lang_japanese)
    LANG_KOREAN -> stringResource(MR.strings.translate_lang_korean)
    LANG_CHINESE -> stringResource(MR.strings.translate_lang_chinese)
    else -> lang
}
