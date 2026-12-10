package eu.kanade.tachiyomi.ui.reader.overlay

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.core.translate.SeriesCharacter
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Delete
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Per-series character list, so the translator uses the right pronouns. Closing
 * is blocked while a typed name has not been added, or it would be lost.
 */
@Composable
fun TranslationCharactersDialog(
    visible: Boolean,
    initial: List<SeriesCharacter>,
    onClosed: (List<SeriesCharacter>) -> Unit,
) {
    if (!visible) return

    var characters by remember { mutableStateOf(initial) }
    var name by remember { mutableStateOf("") }
    val trimmedName = name.trim()
    val existingIndex = characters.indexOfFirst { it.name.equals(trimmedName, ignoreCase = true) }
    val canAdd = trimmedName.isNotEmpty() &&
        (existingIndex >= 0 || characters.size < SeriesCharacter.MAX_PER_SERIES)

    fun addCharacter(isFemale: Boolean) {
        characters = if (existingIndex >= 0) {
            characters.toMutableList().also { it[existingIndex] = SeriesCharacter(trimmedName, isFemale) }
        } else {
            characters + SeriesCharacter(trimmedName, isFemale)
        }
        name = ""
    }

    AlertDialog(
        onDismissRequest = { if (name.isBlank()) onClosed(characters) },
        title = { Text(stringResource(MR.strings.translate_characters_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(MR.strings.translate_characters_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { value ->
                        if (value.length <= MAX_NAME_LENGTH) name = value.replace('\n', ' ')
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(MR.strings.translate_characters_name)) },
                    singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = canAdd, onClick = { addCharacter(true) }) {
                        Text(stringResource(MR.strings.translate_characters_add_she))
                    }
                    TextButton(enabled = canAdd, onClick = { addCharacter(false) }) {
                        Text(stringResource(MR.strings.translate_characters_add_he))
                    }
                }
                characters.asReversed().forEachIndexed { offset, character ->
                    val index = characters.lastIndex - offset
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = character.name,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                characters = characters.map { existing ->
                                    if (existing.name == character.name) {
                                        existing.copy(isFemale = !existing.isFemale)
                                    } else {
                                        existing
                                    }
                                }
                            },
                        ) {
                            Text(
                                text = stringResource(
                                    if (character.isFemale) {
                                        MR.strings.translate_characters_she
                                    } else {
                                        MR.strings.translate_characters_he
                                    },
                                ),
                            )
                        }
                        IconButton(
                            onClick = { characters = characters.filterIndexed { i, _ -> i != index } },
                        ) {
                            Icon(
                                imageVector = MaterialSymbols.Rounded.Delete,
                                contentDescription = stringResource(MR.strings.action_delete),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isBlank(),
                onClick = { onClosed(characters) },
            ) { Text(stringResource(MR.strings.action_close)) }
        },
    )
}

private const val MAX_NAME_LENGTH = 40
