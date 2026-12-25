package me.rerere.rikkahub.ui.pages.setting

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.service.StickerEmotionSuggestion
import me.rerere.rikkahub.service.applyStickerEmotions
import me.rerere.rikkahub.service.generateStickerEmotions
import me.rerere.rikkahub.service.resolveStickerEmotionModel
import me.rerere.rikkahub.service.stickerEmotionTagsFromInput
import me.rerere.rikkahub.ui.components.ui.InputDialogProperties
import me.rerere.rikkahub.ui.components.ui.inputDialogInsets
import org.koin.compose.koinInject

private data class StickerEmotionPreview(
    val sticker: Sticker,
    val failed: Boolean,
    val text: String,
    val checked: Boolean,
)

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
    var saving by remember { mutableStateOf(false) }

    suspend fun runBatch(batch: List<Sticker>) {
        val model = target ?: return
        running = true
        try {
            generateStickerEmotions(batch, model, providers) { completed ->
                completed.forEach { (sticker, tags) ->
                    previews[sticker.id] = StickerEmotionPreview(
                        sticker = sticker,
                        failed = tags == null,
                        text = tags.orEmpty().joinToString("、"),
                        checked = !tags.isNullOrEmpty(),
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            batch.filter { !previews.containsKey(it.id) }.forEach { sticker ->
                previews[sticker.id] = StickerEmotionPreview(sticker, failed = true, text = "", checked = false)
            }
        } finally {
            running = false
        }
    }

    LaunchedEffect(Unit) { runBatch(sources) }
    val rows = sources.mapNotNull { previews[it.id] }
    val failed = rows.filter { it.failed }.map { it.sticker }
    val checked = rows.filter { it.checked }
    val selectedTags = checked.map { stickerEmotionTagsFromInput(it.text) }
    val canSave = !running && !saving && selectedTags.any { !it.isNullOrEmpty() } && selectedTags.none { it == null }
    AlertDialog(
        modifier = Modifier.inputDialogInsets(),
        properties = InputDialogProperties,
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.stickers_ai_emotion_action)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (target == null) {
                    Text(stringResource(R.string.stickers_ai_emotion_missing_model))
                } else {
                    Text(stringResource(R.string.stickers_ai_emotion_model, target.displayName))
                    Text(stringResource(R.string.stickers_ai_emotion_preview_note), style = MaterialTheme.typography.bodySmall)
                    if (running) {
                        Text(stringResource(R.string.stickers_ai_emotion_progress, previews.size, sources.size))
                    }
                    if (failed.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                running = true
                                scope.launch { runBatch(failed) }
                            },
                            enabled = !running && !saving,
                        ) {
                            Text(stringResource(R.string.stickers_ai_emotion_retry, failed.size))
                        }
                    }
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(rows, key = { it.sticker.id }) { row ->
                            val invalid = stickerEmotionTagsFromInput(row.text) == null
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = row.checked,
                                        onCheckedChange = { selected ->
                                            previews[row.sticker.id] = row.copy(checked = selected)
                                        },
                                        enabled = !running && !saving && !row.failed && row.text.isNotBlank(),
                                    )
                                    Text(row.sticker.description, modifier = Modifier.weight(1f))
                                }
                                if (row.failed) {
                                    Text(stringResource(R.string.stickers_ai_emotion_failed), color = MaterialTheme.colorScheme.error)
                                } else {
                                    OutlinedTextField(
                                        value = row.text,
                                        onValueChange = { value ->
                                            previews[row.sticker.id] = row.copy(
                                                text = value,
                                                checked = value.isNotBlank() && (row.checked || row.text.isBlank()),
                                            )
                                        },
                                        enabled = !running && !saving,
                                        modifier = Modifier.fillMaxWidth(),
                                        label = { Text(stringResource(R.string.stickers_ai_emotion_tags)) },
                                        isError = invalid,
                                        supportingText = if (invalid) {
                                            { Text(stringResource(R.string.stickers_ai_emotion_invalid_tags)) }
                                        } else null,
                                    )
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(android.R.string.cancel)) }
        },
        confirmButton = {
            if (target != null) {
                TextButton(
                    enabled = canSave,
                    onClick = {
                        val confirmed = checked.zip(selectedTags) { row, tags -> StickerEmotionSuggestion(row.sticker, tags) }
                        saving = true
                        scope.launch {
                            try {
                                var skipped = 0
                                store.update { latest ->
                                    val result = applyStickerEmotions(latest.stickers, confirmed)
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
}
