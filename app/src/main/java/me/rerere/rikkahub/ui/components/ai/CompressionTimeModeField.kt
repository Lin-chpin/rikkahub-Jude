package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.CompressionTimeMode

@Composable
internal fun CompressionTimeModeField(
    selected: CompressionTimeMode?,
    enabled: Boolean = true,
    onSelect: (CompressionTimeMode) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.compression_time_mode), style = MaterialTheme.typography.titleSmall)
        CompressionTimeMode.entries.forEach { mode ->
            Row(
                Modifier.fillMaxWidth().selectable(
                    selected = selected == mode, enabled = enabled, role = Role.RadioButton,
                    onClick = { onSelect(mode) },
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected == mode, onClick = null, enabled = enabled)
                Column {
                    Text(stringResource(if (mode == CompressionTimeMode.REAL_TIME) R.string.compression_time_real else R.string.compression_time_story))
                    Text(
                        stringResource(if (mode == CompressionTimeMode.REAL_TIME) R.string.compression_time_real_hint else R.string.compression_time_story_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun InitialCompressionTimeModeDialog(onConfirm: (CompressionTimeMode) -> Job) {
    var selected by remember { mutableStateOf<CompressionTimeMode?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.compression_time_first_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.compression_time_first_hint))
                CompressionTimeModeField(selected, enabled = !saving, onSelect = { selected = it })
            }
        },
        confirmButton = {
            TextButton(enabled = selected != null && !saving, onClick = {
                saving = true
                scope.launch {
                    try { onConfirm(requireNotNull(selected)).join() } finally { saving = false }
                }
            }) { Text(stringResource(R.string.confirm)) }
        },
    )
}

private fun CompressionTimeMode.labelRes(): Int =
    if (this == CompressionTimeMode.REAL_TIME) R.string.compression_time_real else R.string.compression_time_story

private fun CompressionTimeMode.hintRes(): Int =
    if (this == CompressionTimeMode.REAL_TIME) R.string.compression_time_real_hint else R.string.compression_time_story_hint

@Composable
internal fun CompressionTimeModeDropdown(
    selected: CompressionTimeMode,
    enabled: Boolean = true,
    onSelect: (CompressionTimeMode) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded && enabled,
        onExpandedChange = { if (enabled) expanded = it },
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = stringResource(selected.labelRes()),
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            singleLine = true,
            label = { Text(stringResource(R.string.compression_time_mode)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded && enabled) },
            supportingText = {
                Text(stringResource(selected.hintRes()), style = MaterialTheme.typography.bodySmall)
            },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(
            expanded = expanded && enabled,
            onDismissRequest = { expanded = false },
        ) {
            CompressionTimeMode.entries.forEach { mode ->
                DropdownMenuItem(
                    text = {
                        Column(Modifier.padding(vertical = 4.dp)) {
                            Text(
                                text = stringResource(mode.labelRes()),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = stringResource(mode.hintRes()),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    onClick = {
                        onSelect(mode)
                        expanded = false
                    },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )
            }
        }
    }
}

@Composable
internal fun RememberCompressionTimeMode(
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onChange,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(stringResource(R.string.compression_time_remember), style = MaterialTheme.typography.bodySmall)
    }
}
