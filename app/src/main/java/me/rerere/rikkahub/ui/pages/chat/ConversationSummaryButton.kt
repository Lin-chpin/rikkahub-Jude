package me.rerere.rikkahub.ui.pages.chat

import android.widget.Toast
import me.rerere.rikkahub.ui.components.ui.InputDialogProperties
import me.rerere.rikkahub.ui.components.ui.inputDialogInsets
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.FileZip
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.estimateCompressionTokens
import me.rerere.rikkahub.ui.components.ui.Tooltip

internal fun formatSummaryStatusWithTokens(baseStatus: String, summaryText: String): String {
    val tokens = if (summaryText.isBlank()) 0 else estimateCompressionTokens(summaryText)
    return if (tokens == 0) "$baseStatus · 0 tokens" else "$baseStatus · 约 $tokens tokens"
}

@Composable
fun ConversationSummaryButton(
    summary: String,
    autoCompressEnabled: Boolean,
    onSummaryChange: (String?) -> Unit,
    modifier: Modifier = Modifier,
    onEditorVisibilityChange: (Boolean) -> Unit = {},
    title: String = "滚动摘要",
    statusLabel: String? = null,
    allowClear: Boolean = true,
    cleaning: Boolean = false,
    onCleanSummary: (((Result<String>) -> Unit) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var editorVisible by rememberSaveable { mutableStateOf(false) }
    var editText by rememberSaveable(summary) {
        mutableStateOf(summary)
    }

    LaunchedEffect(editorVisible) {
        onEditorVisibilityChange(editorVisible)
    }
    DisposableEffect(Unit) {
        onDispose {
            onEditorVisibilityChange(false)
        }
    }

    Tooltip(
        tooltip = {
            Text(title)
        }
    ) {
        IconButton(
            onClick = {
                editText = summary
                editorVisible = true
            },
            modifier = modifier,
        ) {
            Icon(
                imageVector = HugeIcons.FileZip,
                contentDescription = title,
            )
        }
    }

    if (editorVisible) {
        AlertDialog(
            onDismissRequest = { editorVisible = false },
            modifier = Modifier.inputDialogInsets(),
            properties = InputDialogProperties,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(title)
                        val baseStatus = statusLabel ?: if (autoCompressEnabled) "自动更新" else "手动摘要"
                        val statusText = remember(baseStatus, editText) {
                            formatSummaryStatusWithTokens(baseStatus, editText)
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (onCleanSummary != null) {
                        TextButton(
                            enabled = !cleaning && summary.isNotBlank() && editText == summary,
                            onClick = {
                                onCleanSummary { result ->
                                    if (!scope.isActive) return@onCleanSummary
                                    val message = result.fold(
                                        onSuccess = {
                                            editText = it
                                            context.getString(R.string.chat_summary_cleaned)
                                        },
                                        onFailure = {
                                            context.getString(R.string.chat_summary_clean_failed)
                                        },
                                    )
                                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                }
                            },
                        ) {
                            if (cleaning) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else {
                                Text(stringResource(R.string.chat_summary_clean))
                            }
                        }
                    }
                }
            },
            text = {
                OutlinedTextField(
                    value = editText,
                    onValueChange = { editText = it },
                    readOnly = cleaning,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 220.dp, max = 460.dp),
                    label = { Text("摘要内容") },
                    minLines = 10,
                    maxLines = 24,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !cleaning && (allowClear || editText.isNotBlank()),
                    onClick = {
                        onSummaryChange(editText.ifBlank { null })
                        editorVisible = false
                    },
                ) {
                    Text(stringResource(R.string.chat_page_conversation_system_prompt_save))
                }
            },
            dismissButton = {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (allowClear) {
                        TextButton(
                            enabled = !cleaning,
                            onClick = {
                                editText = ""
                                onSummaryChange(null)
                                editorVisible = false
                            },
                        ) {
                            Text(stringResource(R.string.chat_page_conversation_system_prompt_clear))
                        }
                    }
                    TextButton(
                        onClick = { editorVisible = false },
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            },
        )
    }
}
