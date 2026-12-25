package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.StickerImportResult
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.data.model.normalizeStickerGroupName
import me.rerere.rikkahub.ui.components.ui.InputDialogProperties
import me.rerere.rikkahub.ui.components.ui.inputDialogInsets

@Composable
internal fun StickerGroupBar(
    stickers: List<Sticker>,
    groups: List<String>,
    selectedGroup: String?,
    enabled: Boolean,
    onSelect: (String?) -> Unit,
    onGroupOptions: (String) -> Unit,
    onCreate: () -> Unit,
) {
    val counts = remember(stickers) { stickers.groupingBy { normalizeStickerGroupName(it.group).orEmpty() }.eachCount() }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        item {
            FilterChip(
                selected = selectedGroup == null,
                onClick = { onSelect(null) },
                enabled = enabled,
                label = { Text(stringResource(R.string.stickers_group_count, stringResource(R.string.stickers_group_all), stickers.size)) },
            )
        }
        items(groups, key = { it }) { group ->
            val active = selectedGroup == group
            Surface(
                modifier = Modifier
                    .semantics { selected = active }
                    .combinedClickable(
                        enabled = enabled,
                        role = Role.Tab,
                        onClick = { onSelect(group) },
                        onLongClick = { onGroupOptions(group) },
                        onLongClickLabel = stringResource(R.string.stickers_group_options),
                    ),
                shape = MaterialTheme.shapes.small,
                color = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                contentColor = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            ) {
                Text(
                    stringResource(R.string.stickers_group_count, group, counts[group] ?: 0),
                    Modifier.widthIn(max = 240.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        item {
            FilterChip(
                selected = selectedGroup == "",
                onClick = { onSelect("") },
                enabled = enabled,
                label = { Text(stringResource(R.string.stickers_group_count, stringResource(R.string.stickers_group_none), counts[""] ?: 0)) },
            )
        }
        item {
            FilterChip(
                selected = false,
                onClick = onCreate,
                enabled = enabled,
                label = { Text(stringResource(R.string.stickers_group_add_chip)) },
            )
        }
    }
}

@Composable
internal fun StickerGroupNameDialog(
    oldName: String?,
    groups: List<String>,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember(oldName) { mutableStateOf(oldName.orEmpty()) }
    val trimmedName = name.trim()
    val duplicate = trimmedName in groups && trimmedName != oldName
    AlertDialog(
        modifier = Modifier.inputDialogInsets(),
        properties = InputDialogProperties,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (oldName == null) R.string.stickers_group_create else R.string.stickers_group_rename)) },
        text = {
            OutlinedTextField(
                name,
                { name = it },
                label = { Text(stringResource(R.string.stickers_group_name)) },
                singleLine = true,
                isError = duplicate,
                supportingText = if (duplicate) {
                    { Text(stringResource(R.string.stickers_group_duplicate)) }
                } else null,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(enabled = enabled && trimmedName.isNotEmpty() && !duplicate && trimmedName != oldName, onClick = { onConfirm(trimmedName) }) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

internal data class StickerGroupDestination(val name: String? = null, val keepFileGroups: Boolean = false)

private enum class GroupChoice { Existing, New, Ungrouped, File }

@Composable
internal fun StickerImportGroupDialog(
    result: StickerImportResult,
    groups: List<String>,
    activeGroup: String?,
    additions: Int,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (StickerGroupDestination) -> Unit,
) {
    val startGroup = activeGroup?.takeIf { it in groups }
    val initial = when {
        startGroup != null -> GroupChoice.Existing
        result.canKeepFileGroups -> GroupChoice.File
        result.suggestedGroup != null -> GroupChoice.New
        else -> GroupChoice.Ungrouped
    }
    StickerGroupDestinationDialog(
        title = stringResource(R.string.stickers_import_group_title),
        summary = stringResource(
            R.string.stickers_import_overview,
            result.batch.items.size,
            additions,
            result.batch.items.size - additions,
            result.batch.invalid,
        ),
        groups = groups,
        initialChoice = initial,
        startGroup = startGroup,
        suggestedGroup = result.suggestedGroup,
        allowFileGroups = result.canKeepFileGroups,
        isImport = true,
        enabled = enabled && additions > 0,
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
internal fun StickerMoveGroupDialog(
    groups: List<String>,
    activeGroup: String?,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String?) -> Unit,
) {
    val startGroup = activeGroup?.takeIf { it in groups }
    StickerGroupDestinationDialog(
        title = stringResource(R.string.stickers_group_move),
        summary = null,
        groups = groups,
        initialChoice = if (startGroup != null) GroupChoice.Existing else GroupChoice.Ungrouped,
        startGroup = startGroup,
        suggestedGroup = null,
        allowFileGroups = false,
        isImport = false,
        enabled = enabled,
        onDismiss = onDismiss,
        onConfirm = { onConfirm(it.name) },
    )
}

@Composable
private fun StickerGroupDestinationDialog(
    title: String,
    summary: String?,
    groups: List<String>,
    initialChoice: GroupChoice,
    startGroup: String?,
    suggestedGroup: String?,
    allowFileGroups: Boolean,
    isImport: Boolean,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (StickerGroupDestination) -> Unit,
) {
    var choice by remember { mutableStateOf(initialChoice) }
    var existing by remember { mutableStateOf(startGroup) }
    var name by remember { mutableStateOf(suggestedGroup.orEmpty()) }
    val trimmed = name.trim()
    val duplicate = choice == GroupChoice.New && !isImport && trimmed in groups
    val ready = when (choice) {
        GroupChoice.Existing -> existing?.let { it in groups } == true
        GroupChoice.New -> trimmed.isNotEmpty() && !duplicate
        GroupChoice.Ungrouped -> true
        GroupChoice.File -> allowFileGroups
    }
    AlertDialog(
        modifier = Modifier.inputDialogInsets(),
        properties = InputDialogProperties,
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (summary != null) Text(summary, style = MaterialTheme.typography.bodyMedium)
                if (allowFileGroups) GroupOption(
                    stringResource(R.string.stickers_group_keep_file), choice == GroupChoice.File,
                ) { choice = GroupChoice.File }
                GroupOption(
                    stringResource(if (isImport) R.string.stickers_group_from_file else R.string.stickers_group_create),
                    choice == GroupChoice.New,
                ) { choice = GroupChoice.New }
                if (choice == GroupChoice.New) {
                    OutlinedTextField(
                        name,
                        { name = it },
                        label = { Text(stringResource(R.string.stickers_group_name)) },
                        singleLine = true,
                        isError = duplicate,
                        supportingText = if (duplicate) {
                            { Text(stringResource(R.string.stickers_group_duplicate)) }
                        } else null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                GroupOption(stringResource(R.string.stickers_group_none), choice == GroupChoice.Ungrouped) {
                    choice = GroupChoice.Ungrouped
                }
                groups.forEach { group ->
                    GroupOption(group, choice == GroupChoice.Existing && existing == group) {
                        existing = group
                        choice = GroupChoice.Existing
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = enabled && ready, onClick = {
                onConfirm(
                    when (choice) {
                        GroupChoice.Existing -> StickerGroupDestination(existing)
                        GroupChoice.New -> StickerGroupDestination(trimmed)
                        GroupChoice.Ungrouped -> StickerGroupDestination()
                        GroupChoice.File -> StickerGroupDestination(keepFileGroups = true)
                    }
                )
            }) { Text(stringResource(if (isImport) R.string.stickers_import_confirm else R.string.confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun GroupOption(label: String, active: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectable(selected = active, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(selected = active, onClick = null)
        Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun StickerEditorGroupField(value: String, onChange: (String) -> Unit, groups: List<String>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(
            selected = value.isBlank(),
            onClick = { onChange("") },
            label = { Text(stringResource(R.string.stickers_group_none)) },
        )
        groups.forEach { group ->
            FilterChip(
                selected = value == group,
                onClick = { onChange(group) },
                label = { Text(group) },
            )
        }
    }
}
