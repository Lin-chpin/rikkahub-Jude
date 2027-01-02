package me.rerere.rikkahub.ui.components.ai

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
    timeMode: CompressionTimeMode?,
    initialAsDefault: Boolean,
    required: Boolean,
    canUndo: Boolean,
    busy: Boolean,
    onUndo: () -> Job,
    chatModelWindow: Int?,
    onDismiss: () -> Unit,
    onSave: (AutoCompressConfig, Boolean, Boolean) -> Job,
) {
    val scope = rememberCoroutineScope()
    var selectedTimeMode by remember { mutableStateOf(timeMode) }
    var asDefault by remember { mutableStateOf(initialAsDefault) }
    var keepRecentMessages by remember { mutableStateOf(autoCompressConfig?.keepRecentMessages?.toString().orEmpty()) }
    var triggerTokensK by remember {
        mutableStateOf(autoCompressConfig?.triggerTokens?.takeIf { it > 0 }?.let(::exactCompressionK).orEmpty())
    }
    var manualContextTokensK by remember {
        mutableStateOf(initialCompressionContextTokensK(manualContextLength, suggestedContextTokens, forceShowManualContextField))
    }
    val minimumContextTokensK = if (forceShowManualContextField || (manualContextLength ?: 16_000) < 16_000) 4 else 16
    var currentJob by remember { mutableStateOf<Job?>(null) }
    var showErrors by remember { mutableStateOf(false) }
    val isLoading = currentJob?.isActive == true
    val isBusy = isLoading || busy
    val validation = validateCompressionForm(
        keepRecentMessages = keepRecentMessages,
        manualContextTokensK = manualContextTokensK,
        minimumContextTokensK = minimumContextTokensK,
        triggerTokensK = triggerTokensK,
        chatModelWindow = chatModelWindow,
        usesChatModel = budget.usesChatModel,
    )
    val displayedTrigger = validation.triggerTokens?.takeUnless { validation.triggerTokensError } ?: triggerTokens

    fun submit(compressNow: Boolean) {
        showErrors = true
        if (isBusy || !validation.isValid || selectedTimeMode == null) return
        val config = (autoCompressConfig ?: AutoCompressConfig()).copy(
            enabled = true,
            timeMode = selectedTimeMode,
            contextTokens = requireNotNull(validation.manualContextTokens),
            triggerTokens = requireNotNull(validation.triggerTokens),
            keepRecentMessages = requireNotNull(validation.keepRecentMessages),
        )
        // Saving can satisfy the required setup before the subsequent compression finishes.
        val job = onSave(config, asDefault, compressNow)
        currentJob = if (required) job else scope.launch { awaitCompressionDialogJob(job) }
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
        onDismissRequest = { if (!required && !isBusy) onDismiss() },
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
                                formatCompressionTokens(usedTokens), exactCompressionK(displayedTrigger) + "k",
                                compressionUsagePercent(usedTokens, displayedTrigger),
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
                    CompressionDefaultsCheckbox(asDefault, enabled = !busy, onChange = { asDefault = it })
                    CompressionTimeModeField(selected = selectedTimeMode, enabled = !busy, onSelect = { selectedTimeMode = it })
                    Text(stringResource(R.string.compression_time_existing_hint), style = MaterialTheme.typography.bodySmall)
                    if (!required) {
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
                    }
                    OutlinedTextField(
                        value = manualContextTokensK,
                        onValueChange = { manualContextTokensK = it },
                        label = { Text(stringResource(R.string.compression_context_manual_label) + " *") },
                        placeholder = {
                            Text(if (forceShowManualContextField && suggestedContextTokens == null) {
                                compressionContextPlaceholderK(usedTokens)
                            } else "128")
                        },
                        supportingText = {
                            Text(stringResource(when {
                                showErrors && validation.manualContextError && minimumContextTokensK == 4 -> R.string.compression_context_manual_small_error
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
                    OutlinedTextField(
                        value = triggerTokensK,
                        onValueChange = { triggerTokensK = it },
                        label = { Text(stringResource(R.string.compression_context_trigger_label) + " *") },
                        placeholder = { Text(exactCompressionK(triggerTokens)) },
                        isError = validation.exceedsMaximum || (showErrors && validation.triggerTokensError),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (validation.exceedsMaximum || (showErrors && validation.triggerTokensError)) {
                        val message = if (validation.exceedsMaximum) {
                            stringResource(R.string.compression_trigger_maximum, exactCompressionK(requireNotNull(validation.maximumTrigger)))
                        } else stringResource(R.string.compression_context_trigger_error, exactCompressionK(validation.minimumTrigger))
                        Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(
                        value = keepRecentMessages,
                        onValueChange = { keepRecentMessages = it },
                        label = { Text(stringResource(R.string.chat_page_compress_keep_recent) + " *") },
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
                if (!required) TextButton(onClick = { currentJob?.cancel(); currentJob = null }) { Text(stringResource(R.string.cancel)) }
            } else {
                Row(horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    val canSubmit = !busy && selectedTimeMode != null && !validation.exceedsMaximum
                    TextButton(enabled = canSubmit, onClick = { submit(false) }) { Text(stringResource(R.string.chat_page_save)) }
                    TextButton(enabled = canSubmit, onClick = { submit(true) }) { Text(stringResource(R.string.compression_run_now)) }
                }
            }
        },
        dismissButton = { if (!required && !isLoading) TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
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
