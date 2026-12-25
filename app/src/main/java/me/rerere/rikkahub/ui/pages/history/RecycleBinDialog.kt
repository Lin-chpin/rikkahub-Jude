package me.rerere.rikkahub.ui.pages.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.RecycleBinEntry
import me.rerere.rikkahub.data.db.entity.RecycleBinKind
import org.koin.androidx.compose.koinViewModel

@Composable
internal fun ConversationTrashConfirmation(
    target: Any,
    countFavorites: suspend () -> Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val count by produceState<Int?>(null, target) {
        value = safelyChangeTrash { countFavorites() } ?: -1
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.recycle_bin_move_title)) },
        text = {
            Text(when (val favoriteCount = count) {
                null -> stringResource(R.string.recycle_bin_count_loading)
                -1 -> stringResource(R.string.recycle_bin_operation_failed)
                else -> stringResource(R.string.recycle_bin_move_description, favoriteCount)
            })
        },
        confirmButton = {
            TextButton(enabled = (count ?: -1) >= 0, onClick = onConfirm) {
                Text(stringResource(R.string.history_page_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.history_page_cancel)) }
        },
    )
}

@Composable
internal fun RecycleBinDialog(onDismiss: () -> Unit, vm: HistoryVM = koinViewModel()) {
    val entries by vm.trashEntries.collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<RecycleBinEntry?>(null) }
    var busy by remember { mutableStateOf(false) }
    var hasError by remember { mutableStateOf(false) }
    val untitled = stringResource(R.string.favorite_page_untitled_conversation)

    fun change(operation: suspend () -> Boolean) {
        if (busy) return
        busy = true
        hasError = false
        scope.launch {
            try {
                hasError = safelyChangeTrash(operation) != true
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.recycle_bin_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (hasError) {
                    Text(
                        text = stringResource(R.string.recycle_bin_restore_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (entries.isEmpty()) {
                    Text(stringResource(R.string.recycle_bin_empty))
                } else {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                        items(entries, key = { it.id }) { entry ->
                            Column {
                                Text(
                                    text = entry.title.ifBlank { untitled },
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    stringResource(
                                        if (entry.kind == RecycleBinKind.CONVERSATION) R.string.recycle_bin_kind_conversation
                                        else R.string.favorite_page_title,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(enabled = !busy, onClick = { change { vm.restore(entry) } }) {
                                        Text(stringResource(R.string.recycle_bin_restore))
                                    }
                                    TextButton(enabled = !busy, onClick = { pending = entry }) {
                                        Text(stringResource(R.string.recycle_bin_delete_permanently))
                                    }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
        },
    )

    pending?.let { entry ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.recycle_bin_delete_permanently)) },
            text = { Text(stringResource(R.string.recycle_bin_permanent_description)) },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    change { vm.discard(entry) }
                }) { Text(stringResource(R.string.history_page_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text(stringResource(R.string.history_page_cancel)) }
            },
        )
    }
}

internal suspend fun <T> safelyChangeTrash(action: suspend () -> T): T? = try {
    action()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
