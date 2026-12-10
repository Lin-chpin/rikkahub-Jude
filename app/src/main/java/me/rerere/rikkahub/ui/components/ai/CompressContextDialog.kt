package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.ui.components.ui.RabbitLoadingIndicator

@Composable
fun CompressContextDialog(
    autoCompressConfig: AutoCompressConfig?,
    onDismiss: () -> Unit,
    onSaveConfig: (
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int,
        autoCompress: Boolean,
        triggerTokens: Int?,
    ) -> Unit,
    onConfirm: (
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int,
        autoCompress: Boolean,
        triggerTokens: Int?,
    ) -> Job
) {
    val persistedAdditionalPrompt = autoCompressConfig?.additionalPrompt.orEmpty()
    val persistedTargetTokens = autoCompressConfig?.targetTokens ?: 2000
    var keepRecentMessages by remember {
        mutableStateOf(autoCompressConfig?.keepRecentMessages?.toString().orEmpty())
    }
    var triggerTokensK by remember {
        mutableStateOf(compressionTriggerTokensK(autoCompressConfig?.triggerTokens))
    }
    var autoCompress by remember { mutableStateOf(autoCompressConfig?.enabled ?: false) }
    var currentJob by remember { mutableStateOf<Job?>(null) }
    val isLoading = currentJob?.isActive == true
    var submittedForCompression by remember { mutableStateOf<Boolean?>(null) }
    val validation = validateCompressionForm(
        autoCompress, triggerTokensK, keepRecentMessages, submittedForCompression == true,
    )
    val showErrors = submittedForCompression != null
    val showSaveConfigButton = autoCompress ||
        autoCompress != (autoCompressConfig?.enabled ?: false) ||
        triggerTokensK != compressionTriggerTokensK(autoCompressConfig?.triggerTokens) ||
        keepRecentMessages != autoCompressConfig?.keepRecentMessages?.toString().orEmpty()

    // Monitor job completion
    LaunchedEffect(currentJob) {
        currentJob?.join()
        if (currentJob?.isCompleted == true && currentJob?.isCancelled == false) {
            onDismiss()
        }
        currentJob = null
    }

    AlertDialog(
        onDismissRequest = {
            if (!isLoading) {
                onDismiss()
            }
        },
        title = {
            Text(stringResource(R.string.chat_page_compress_context_title))
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (isLoading) {
                    // Loading state
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RabbitLoadingIndicator(
                            modifier = Modifier.size(32.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(stringResource(R.string.chat_page_compressing))
                    }
                } else {
                    Text(stringResource(R.string.chat_page_compress_context_desc))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.chat_page_compress_auto),
                            style = MaterialTheme.typography.labelMedium
                        )
                        Switch(
                            checked = autoCompress,
                            onCheckedChange = { autoCompress = it },
                        )
                    }

                    OutlinedTextField(
                        value = triggerTokensK,
                        onValueChange = { triggerTokensK = it },
                        suffix = { Text("k") },
                        label = { Text(stringResource(R.string.chat_page_compress_trigger_tokens)) },
                        placeholder = { Text(stringResource(R.string.chat_page_compress_trigger_hint)) },
                        supportingText = {
                            Text(stringResource(
                                if (showErrors && validation.triggerError) R.string.chat_page_compress_trigger_error
                                else R.string.chat_page_compress_trigger_help
                            ))
                        },
                        isError = showErrors && validation.triggerError,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = keepRecentMessages,
                        onValueChange = { keepRecentMessages = it },
                        label = { Text(stringResource(R.string.chat_page_compress_keep_recent)) },
                        placeholder = { Text(stringResource(R.string.chat_page_compress_keep_hint)) },
                        supportingText = {
                            Text(
                                stringResource(
                                    if (showErrors && validation.keepRecentError) R.string.chat_page_compress_keep_error
                                    else R.string.chat_page_compress_keep_help
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        },
                        isError = showErrors && validation.keepRecentError,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    // Warning text
                    Text(
                        text = stringResource(R.string.chat_page_compress_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            if (isLoading) {
                TextButton(onClick = {
                    currentJob?.cancel()
                    currentJob = null
                }) {
                    Text(stringResource(R.string.cancel))
                }
            } else {
                Row(
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showSaveConfigButton) {
                        TextButton(onClick = {
                            submittedForCompression = false
                            val result = validateCompressionForm(autoCompress, triggerTokensK, keepRecentMessages, false)
                            if (result.isValid) {
                                // Disabling automation can preserve an existing retention value without requiring a manual run.
                                onSaveConfig(
                                    persistedAdditionalPrompt, persistedTargetTokens,
                                    result.keepRecentMessages ?: autoCompressConfig?.keepRecentMessages ?: 32,
                                    autoCompress, result.triggerTokens,
                                )
                            }
                        }) {
                            Text(stringResource(R.string.chat_page_save))
                        }
                    }
                    TextButton(onClick = {
                        submittedForCompression = true
                        val result = validateCompressionForm(autoCompress, triggerTokensK, keepRecentMessages, true)
                        if (result.isValid) {
                            currentJob = onConfirm(
                                persistedAdditionalPrompt, persistedTargetTokens, requireNotNull(result.keepRecentMessages),
                                autoCompress, result.triggerTokens,
                            )
                        }
                    }) {
                        Text(stringResource(R.string.confirm))
                    }
                }
            }
        },
        dismissButton = {
            if (!isLoading) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    )
}
