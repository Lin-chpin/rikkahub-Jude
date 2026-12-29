package me.rerere.rikkahub.ui.pages.setting

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ProviderManager
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.service.MaxStickerEmotionTags
import me.rerere.rikkahub.service.StickerEmotionPreview
import me.rerere.rikkahub.service.applyStickerEmotions
import me.rerere.rikkahub.service.generateStickerEmotions
import me.rerere.rikkahub.service.resolveStickerEmotionModel
import me.rerere.rikkahub.ui.components.ui.InputDialogProperties
import me.rerere.rikkahub.ui.components.ui.StickerImage
import me.rerere.rikkahub.ui.components.ui.StickerPreview
import me.rerere.rikkahub.ui.components.ui.inputDialogInsets
import org.koin.compose.koinInject

private data class TagEditor(val id: String, val index: Int, val value: String)

@Composable
internal fun StickerEmotionBatchDialog(
    stickers: List<Sticker>,
    settings: Settings,
    assistant: Assistant? = null,
    onDismiss: () -> Unit,
    onSaved: () -> Unit = {},
) {
    val context = LocalContext.current
    val store = koinInject<SettingsStore>()
    val providers = koinInject<ProviderManager>()
    val scope = rememberCoroutineScope()
    val target = remember { resolveStickerEmotionModel(settings, assistant) }
    val sources = remember(stickers) { stickers.distinctBy(Sticker::id) }
    val previews = remember { mutableStateMapOf<String, StickerEmotionPreview>() }
    var running by remember { mutableStateOf(target != null) }
    var processed by remember { mutableStateOf(0) }
    var editor by remember { mutableStateOf<TagEditor?>(null) }
    var zoom by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    suspend fun runBatch(batch: List<Sticker>) {
        val model = target ?: return
        running = true
        batch.forEach { previews.remove(it.id) }
        processed = sources.size - batch.size
        try {
            generateStickerEmotions(batch, model, providers) { completed ->
                completed.forEach { (sticker, tags) ->
                    val row = previews[sticker.id] ?: StickerEmotionPreview(sticker)
                    previews[sticker.id] = row.withSuggestion(tags)
                    processed++
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep completed batches editable even if the provider fails to initialize or stops responding.
        } finally {
            running = false
        }
    }

    LaunchedEffect(Unit) { runBatch(sources) }
    val rows = sources.map { previews[it.id] ?: StickerEmotionPreview(it) }
    val groups = emotionBatchGroups(rows, running)
    val failed = rows.filter { it.retryable }.map { it.sticker }
    val listState = rememberLazyListState()
    LaunchedEffect(running) {
        if (!running) listState.scrollToItem(0)
    }
    val selectedCount = rows.count { it.checked }
    val canSave = !running && !saving && editor == null && selectedCount > 0
    AlertDialog(
        modifier = Modifier.inputDialogInsets(),
        properties = InputDialogProperties,
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.stickers_ai_emotion_action)) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp), state = listState) {
                item {
                    Text(
                        if (target == null) stringResource(R.string.stickers_ai_emotion_missing_model)
                        else stringResource(R.string.stickers_ai_emotion_model, target.displayName),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(stringResource(R.string.stickers_ai_emotion_preview_note), style = MaterialTheme.typography.bodySmall)
                    FlowRow(verticalArrangement = Arrangement.Center) {
                        Row(
                            modifier = Modifier.align(Alignment.CenterVertically).padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (running) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            }
                            Text(
                                if (running) stringResource(R.string.stickers_ai_emotion_running, processed, sources.size)
                                else stringResource(R.string.stickers_ai_emotion_progress, sources.size, sources.size),
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (!running && target != null && failed.isNotEmpty()) {
                            TextButton(
                                onClick = {
                                    running = true
                                    scope.launch { runBatch(failed) }
                                },
                                enabled = !saving && editor == null,
                            ) {
                                Text(stringResource(R.string.stickers_ai_emotion_retry, failed.size))
                            }
                        }
                    }
                }
                groups.forEach { group ->
                    if (!running) {
                        item { EmotionGroupHeader(group.first().unrecognized, group.size) }
                    }
                    itemsIndexed(group, key = { _, row -> row.sticker.id }) { index, row ->
                        if (running || index > 0) HorizontalDivider()
                        EmotionRow(
                            row = row,
                            editor = editor,
                            busy = running || saving,
                            pending = running && row.sticker.id !in previews,
                            onZoom = { zoom = row.sticker.url },
                            onEditor = { editor = it },
                            onUpdate = { previews[row.sticker.id] = it },
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(android.R.string.cancel)) }
        },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.stickers_ai_emotion_selected, selectedCount),
                    modifier = Modifier.align(Alignment.CenterVertically),
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(
                    enabled = canSave,
                    onClick = {
                        saving = true
                        scope.launch {
                            try {
                                var skipped = 0
                                store.update { latest ->
                                    val result = applyStickerEmotions(latest.stickers, rows)
                                    skipped = result.skipped
                                    latest.copy(stickers = result.stickers)
                                }
                                if (skipped > 0) {
                                    Toast.makeText(
                                        context, context.getString(R.string.stickers_ai_emotion_skipped, skipped), Toast.LENGTH_LONG,
                                    ).show()
                                }
                                onSaved()
                                onDismiss()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                Toast.makeText(context, R.string.stickers_ai_emotion_save_error, Toast.LENGTH_LONG).show()
                            } finally {
                                saving = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.stickers_ai_emotion_save)) }
            }
        },
    )
    zoom?.let { StickerPreview(it) { zoom = null } }
}

internal fun emotionBatchGroups(
    rows: List<StickerEmotionPreview>,
    running: Boolean,
): List<List<StickerEmotionPreview>> {
    if (running) return listOf(rows)
    return rows.partition { it.unrecognized }.toList().filter { it.isNotEmpty() }
}

@Composable
private fun EmotionGroupHeader(unrecognized: Boolean, count: Int) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = if (unrecognized) colors.errorContainer else colors.primaryContainer,
        contentColor = if (unrecognized) colors.onErrorContainer else colors.onPrimaryContainer,
    ) {
        Text(
            stringResource(
                if (unrecognized) R.string.stickers_ai_emotion_unrecognized else R.string.stickers_ai_emotion_completed,
                count,
            ),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            style = MaterialTheme.typography.titleSmall,
        )
    }
}

@Composable
private fun EmotionRow(
    row: StickerEmotionPreview,
    editor: TagEditor?,
    busy: Boolean,
    pending: Boolean,
    onZoom: () -> Unit,
    onEditor: (TagEditor?) -> Unit,
    onUpdate: (StickerEmotionPreview) -> Unit,
) {
    val sticker = row.sticker
    val enabled = !busy && editor == null
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            Modifier.size(76.dp).clip(RoundedCornerShape(14.dp))
                .clickable(onClickLabel = stringResource(R.string.stickers_ai_emotion_zoom), onClick = onZoom),
        ) {
            StickerImage(sticker.url, sticker.description, Modifier.matchParentSize())
            Surface(modifier = Modifier.align(Alignment.BottomEnd), shape = RoundedCornerShape(6.dp)) {
                Text("⤢", Modifier.padding(horizontal = 4.dp))
            }
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(sticker.description, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Checkbox(
                    checked = row.checked,
                    enabled = !busy && row.selectable,
                    onCheckedChange = { onUpdate(row.copy(checked = it)) },
                )
            }
            val status = when {
                row.tags.size > MaxStickerEmotionTags -> R.string.stickers_emotion_limit
                pending -> null
                row.failed -> R.string.stickers_ai_emotion_failed
                row.tags.isEmpty() && sticker.emotionTags.isNotEmpty() -> R.string.stickers_ai_emotion_clear
                row.tags.isEmpty() -> R.string.stickers_ai_emotion_empty
                row.manual -> R.string.stickers_ai_emotion_manual
                else -> R.string.stickers_ai_emotion_suggested
            }
            if (status != null) {
                Text(
                    stringResource(status),
                    color = if (row.failed || row.tags.isEmpty() || row.tags.size > MaxStickerEmotionTags)
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.tags.forEachIndexed { index, tag ->
                    InputChip(
                        selected = editor?.id == sticker.id && editor.index == index,
                        enabled = enabled,
                        onClick = { onEditor(TagEditor(sticker.id, index, tag)) },
                        label = { Text(tag) },
                        trailingIcon = {
                            Icon(
                                HugeIcons.Cancel01,
                                stringResource(R.string.stickers_emotion_remove, tag),
                                Modifier.clickable(enabled = enabled) {
                                    row.edited(index, null)?.let(onUpdate)
                                }.padding(4.dp).size(16.dp),
                            )
                        },
                    )
                }
                if (row.tags.size < MaxStickerEmotionTags) {
                    TextButton(
                        enabled = enabled,
                        onClick = { onEditor(TagEditor(sticker.id, row.tags.size, "")) },
                    ) { Text(stringResource(R.string.stickers_ai_emotion_add)) }
                }
            }
            if (editor != null && editor.id == sticker.id) {
                val focus = remember { FocusRequester() }
                val edited = row.edited(editor.index, editor.value)
                val invalid = edited == null && editor.value.isNotEmpty()
                fun commit() {
                    if (edited != null) {
                        onUpdate(edited)
                        onEditor(null)
                    }
                }
                OutlinedTextField(
                    value = editor.value,
                    onValueChange = { onEditor(editor.copy(value = it)) },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    label = { Text(stringResource(R.string.stickers_ai_emotion_tags)) },
                    singleLine = true,
                    isError = invalid,
                    supportingText = if (invalid) {
                        { Text(stringResource(R.string.stickers_ai_emotion_invalid_tags)) }
                    } else null,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { commit() }),
                )
                LaunchedEffect(focus) { focus.requestFocus() }
                FlowRow {
                    TextButton(onClick = { commit() }, enabled = edited != null) { Text(stringResource(R.string.confirm)) }
                    TextButton(onClick = { onEditor(null) }) { Text(stringResource(R.string.cancel)) }
                }
            }
        }
    }
}
