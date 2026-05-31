package eu.kanade.tachiyomi.ui.reader.overlay

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.core.translate.TranslationEngine
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Series-wide OCR source-language picker. Defaults to Auto (run all CJK
 * recognizers and pick by script). Pinning a language is the reliable fix when
 * auto-detection guesses wrong on overlapping scripts (Chinese vs Japanese).
 *
 * [current] is the persisted value for this series ("ja"/"ko"/"zh" or
 * [TranslationEngine.SOURCE_AUTO]); [onSelected] commits the choice.
 */
@Composable
fun TranslationLanguageDialog(
    visible: Boolean,
    current: String,
    onSelected: (lang: String) -> Unit,
    onDismissed: () -> Unit,
) {
    if (!visible) return

    val options = listOf(TranslationEngine.SOURCE_AUTO) + TranslationEngine.SUPPORTED_SOURCE_LANGS

    AlertDialog(
        onDismissRequest = onDismissed,
        title = { Text(stringResource(MR.strings.translate_language_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                options.forEach { lang ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelected(lang) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = lang == current, onClick = { onSelected(lang) })
                        Text(
                            text = langLabel(lang),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissed) { Text(stringResource(MR.strings.action_close)) }
        },
    )
}

@Composable
private fun langLabel(lang: String): String = when (lang) {
    TranslationEngine.SOURCE_AUTO -> stringResource(MR.strings.translate_lang_auto)
    "ja" -> stringResource(MR.strings.translate_lang_japanese)
    "ko" -> stringResource(MR.strings.translate_lang_korean)
    "zh" -> stringResource(MR.strings.translate_lang_chinese)
    else -> lang
}
