package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.BorderStroke
import me.rerere.rikkahub.ui.components.ui.InputDialogProperties
import me.rerere.rikkahub.ui.components.ui.inputDialogInsets
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.CompressionTimeMode
import me.rerere.rikkahub.service.compressionTriggerExceedsChatWindow
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.service.CompressionContextBudget
import me.rerere.rikkahub.ui.components.ui.RabbitLoadingIndicator

@Composable
internal fun CompressContextDialog(
    autoCompressConfig: AutoCompressConfig?,
    budget: CompressionContextBudget,
    usedTokens: Long,
    triggerTokens: Int,
    manualContextLength: Int?,
    suggestedContextTokens: Int? = null,
    forceShowManualContextField: Boolean = false,
    timeMode: CompressionTimeMode,
    assistantDefaultTimeMode: CompressionTimeMode? = null,
    onSaveTimeMode: (CompressionTimeMode, Boolean) -> Job,
    canUndo: Boolean,
    busy: Boolean,
    onUndo: () -> Job,
    chatModelWindow: Int?,
    onDismiss: () -> Unit,
    onSaveModelContext: (contextLength: Int?, fallbackConfirmed: Boolean) -> Job,
    onSaveConfig: (
        additionalPrompt: String, targetTokens: Int, keepRecentMessages: Int,
        autoCompress: Boolean, triggerTokens: Int?,
    ) -> Unit,
    onConfirm: (
        additionalPrompt: String, targetTokens: Int, keepRecentMessages: Int,
        autoCompress: Boolean, triggerTokens: Int?,
    ) -> Job,
) {
    val scope = rememberCoroutineScope()
    var selectedTimeMode by remember { mutableStateOf(timeMode) }
    var rememberTimeMode by remember { mutableStateOf(assistantDefaultTimeMode == timeMode) }
    var keepRecentMessages by remember { mutableStateOf(autoCompressConfig?.keepRecentMessages?.toString().orEmpty()) }
    var triggerTokensK by remember {
        mutableStateOf(autoCompressConfig?.triggerTokens?.takeIf { it > 0 }?.let { (it / 1000).toString() }.orEmpty())
    }
    var manualContextTokensK by remember {
        mutableStateOf(initialCompressionContextTokensK(manualContextLength, suggestedContextTokens, forceShowManualContextField))
    }
    val showManualContextField = budget.showManualContextField || forceShowManualContextField
    val minimumContextTokensK = if (forceShowManualContextField) 4 else 16
    var currentJob by remember { mutableStateOf<Job?>(null) }
    var showErrors by remember { mutableStateOf(false) }
    val isLoading = currentJob?.isActive == true
    val isBusy = isLoading || busy
    val validation = validateCompressionForm(
        keepRecentMessages = keepRecentMessages,
        manualContextTokensK = manualContextTokensK,
        showManualContextField = showManualContextField,
        minimumContextTokensK = minimumContextTokensK,
        manualContextRequired = forceShowManualContextField,
        triggerTokensK = triggerTokensK,
    )

    fun submit(compressNow: Boolean) {
        showErrors = true
        val result = validateCompressionForm(
            keepRecentMessages = keepRecentMessages,
            manualContextTokensK = manualContextTokensK,
            showManualContextField = showManualContextField,
            minimumContextTokensK = minimumContextTokensK,
            manualContextRequired = forceShowManualContextField,
            triggerTokensK = triggerTokensK,
        )
        if (!result.isValid) return
        currentJob = scope.launch {
            awaitCompressionDialogJob(onSaveTimeMode(selectedTimeMode, rememberTimeMode))
            // Saving the selected model window must finish before a manual compression reads settings.
            if (showManualContextField) {
                awaitCompressionDialogJob(onSaveModelContext(result.manualContextTokens, result.manualContextTokens == null))
            }
            val additionalPrompt = autoCompressConfig?.additionalPrompt.orEmpty()
            val targetTokens = autoCompressConfig?.targetTokens ?: 2000
            val keep = requireNotNull(result.keepRecentMessages)
            if (compressNow) {
                awaitCompressionDialogJob(onConfirm(additionalPrompt, targetTokens, keep, true, result.triggerTokens))
            } else {
                onSaveConfig(additionalPrompt, targetTokens, keep, true, result.triggerTokens)
            }
        }
    }

    var isUndoing by remember { mutableStateOf(false) }
    LaunchedEffect(currentJob) {
        val job = currentJob ?: return@LaunchedEffect
        job.join()
        isUndoing = false
        if (!job.isCancelled) onDismiss()
        currentJob = null
    }

    AlertDialog(
        onDismissRequest = { if (!isBusy) onDismiss() },
        modifier = Modifier.inputDialogInsets(),
        properties = InputDialogProperties,
        title = { Text(stringResource(R.string.chat_page_compress_context_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.compression_context_automatic_hint))
                        Text(
                            stringResource(
                                R.string.compression_context_model_window,
                                formatCompressionTokens(budget.modelContextTokens.toLong()),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            stringResource(
                                R.string.compression_context_usage,
                                formatCompressionTokens(usedTokens), formatCompressionTokens(triggerTokens.toLong()),
                                compressionUsagePercent(usedTokens, triggerTokens),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (isLoading) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        RabbitLoadingIndicator(Modifier.size(32.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.compression_operation_in_progress))
                    }
                } else {
                    CompressionTimeModeDropdown(
                        selected = selectedTimeMode,
                        enabled = !busy,
                        onSelect = {
                            selectedTimeMode = it
                            rememberTimeMode = assistantDefaultTimeMode == it
                        },
                    )
                    Text(stringResource(R.string.compression_time_existing_hint), style = MaterialTheme.typography.bodySmall)
                    RememberCompressionTimeMode(rememberTimeMode, enabled = !busy, onChange = { rememberTimeMode = it })
                    FilledTonalButton(
                        shape = RoundedCornerShape(20.dp),
                        enabled = canUndo && !isBusy && !isUndoing,
                        onClick = {
                            isUndoing = true
                            currentJob = scope.launch { awaitCompressionDialogJob(onUndo()) }
                        },
                    ) {
                        if (isUndoing) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.compression_undoing))
                        } else {
                            Text(stringResource(R.string.compression_undo_last))
                        }
                    }
                    if (!canUndo && !busy) {
                        Text(stringResource(R.string.compression_undo_no_record), style = MaterialTheme.typography.bodySmall)
                    }
                    if (showManualContextField) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.3f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    stringResource(R.string.compression_context_manual_title),
                                    color = MaterialTheme.colorScheme.tertiary,
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                OutlinedTextField(
                                    value = manualContextTokensK,
                                    onValueChange = { manualContextTokensK = it },
                                    label = { Text(stringResource(R.string.compression_context_manual_label)) },
                                    suffix = { Text("k") },
                                    placeholder = {
                                        Text(if (forceShowManualContextField && suggestedContextTokens == null) {
                                            compressionContextPlaceholderK(usedTokens)
                                        } else "128")
                                    },
                                    supportingText = {
                                        Text(stringResource(when {
                                            showErrors && validation.manualContextError && forceShowManualContextField -> R.string.compression_context_manual_small_error
                                            showErrors && validation.manualContextError -> R.string.compression_context_manual_error
                                            forceShowManualContextField && suggestedContextTokens != null -> R.string.compression_context_server_limit_hint
                                            forceShowManualContextField -> R.string.compression_context_server_unknown_hint
                                            else -> R.string.compression_context_manual_hint
                                        }))
                                    },
                                    isError = showErrors && validation.manualContextError,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = triggerTokensK,
                        onValueChange = { triggerTokensK = it },
                        label = { Text(stringResource(R.string.compression_context_trigger_label)) },
                        suffix = { Text("k") },
                        placeholder = { Text((triggerTokens / 1000).toString()) },
                        supportingText = {
                            Text(stringResource(
                                if (showErrors && validation.triggerTokensError) R.string.compression_context_trigger_error
                                else R.string.compression_context_trigger_hint,
                            ), style = MaterialTheme.typography.bodySmall)
                        },
                        isError = showErrors && validation.triggerTokensError,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (compressionTriggerExceedsChatWindow(validation.triggerTokens, chatModelWindow)) {
                        Text(stringResource(R.string.compression_trigger_window_warning), color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(
                        value = keepRecentMessages,
                        onValueChange = { keepRecentMessages = it },
                        label = { Text(stringResource(R.string.chat_page_compress_keep_recent)) },
                        placeholder = { Text(stringResource(R.string.chat_page_compress_keep_hint)) },
                        supportingText = {
                            Text(stringResource(
                                if (showErrors && validation.keepRecentError) R.string.chat_page_compress_keep_error
                                else R.string.chat_page_compress_keep_help,
                            ), style = MaterialTheme.typography.bodySmall)
                        },
                        isError = showErrors && validation.keepRecentError,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(stringResource(R.string.chat_page_compress_warning), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            if (isLoading) {
                TextButton(onClick = { currentJob?.cancel(); currentJob = null }) { Text(stringResource(R.string.cancel)) }
            } else {
                Row(horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !busy, onClick = { submit(false) }) { Text(stringResource(R.string.chat_page_save)) }
                    TextButton(enabled = !busy, onClick = { submit(true) }) { Text(stringResource(R.string.confirm)) }
                }
            }
        },
        dismissButton = { if (!isLoading) TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

private suspend fun awaitCompressionDialogJob(job: Job) {
    try {
        job.join()
        if (job.isCancelled) throw CancellationException("Compression dialog operation was cancelled")
    } finally {
        if (!job.isCompleted) job.cancel()
    }
}
