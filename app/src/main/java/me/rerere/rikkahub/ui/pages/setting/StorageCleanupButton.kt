package me.rerere.rikkahub.ui.pages.setting

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.StorageBusyException
import me.rerere.rikkahub.service.StorageCleanupReport
import me.rerere.rikkahub.service.StorageCleanupService
import org.koin.compose.koinInject

private sealed interface CleanupState {
    data object Idle : CleanupState
    data object Working : CleanupState
    data class Result(val report: StorageCleanupReport) : CleanupState
    data class Error(@StringRes val reason: Int) : CleanupState
}

// Only confirmed operations outlive the page. A scan and its confirmation belong to one screen.
private val cleanup = MutableStateFlow<CleanupState>(CleanupState.Idle)
internal val storageCleanupRunning = cleanup.map { it == CleanupState.Working }

private suspend fun requestReport(action: suspend () -> StorageCleanupReport): CleanupState =
    try {
        CleanupState.Result(action())
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: StorageBusyException) {
        CleanupState.Error(R.string.storage_cleanup_busy)
    } catch (_: Exception) {
        CleanupState.Error(R.string.storage_cleanup_error)
    }

private fun startCleanup(appScope: AppScope, service: StorageCleanupService, report: StorageCleanupReport) {
    if (!cleanup.compareAndSet(CleanupState.Idle, CleanupState.Working)) return
    appScope.launch {
        try {
            cleanup.value = requestReport { service.clean(report) }
        } finally {
            cleanup.compareAndSet(CleanupState.Working, CleanupState.Idle)
        }
    }
}

@Composable
internal fun StorageCleanupButton() {
    val service = koinInject<StorageCleanupService>()
    val appScope = koinInject<AppScope>()
    val scope = rememberCoroutineScope()
    var scan by remember { mutableStateOf<CleanupState>(CleanupState.Idle) }
    val operation by cleanup.collectAsStateWithLifecycle()
    val confirmed = operation != CleanupState.Idle
    val state = if (confirmed) operation else scan
    val label = when {
        state != CleanupState.Working -> R.string.storage_cleanup_title
        confirmed -> R.string.storage_cleanup_running
        else -> R.string.storage_cleanup_scanning
    }
    FilledTonalButton(
        onClick = {
            scan = CleanupState.Working
            scope.launch { scan = requestReport { service.scan() } }
        },
        enabled = state == CleanupState.Idle,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    ) {
        Text(stringResource(label))
    }

    fun dismiss() {
        scan = CleanupState.Idle
        if (confirmed) cleanup.compareAndSet(state, CleanupState.Idle)
    }

    when (state) {
        is CleanupState.Error -> AlertDialog(
            onDismissRequest = ::dismiss,
            text = { Text(stringResource(state.reason)) },
            confirmButton = { CloseButton(::dismiss) },
        )
        is CleanupState.Result -> AlertDialog(
            onDismissRequest = ::dismiss,
            title = {
                Text(stringResource(if (confirmed) R.string.storage_cleanup_done else R.string.storage_cleanup_review))
            },
            text = { CleanupDetails(state.report, confirmed) },
            confirmButton = {
                if (confirmed) {
                    CloseButton(::dismiss)
                } else {
                    TextButton(onClick = {
                        if (scan === state) {
                            scan = CleanupState.Idle
                            startCleanup(appScope, service, state.report)
                        }
                    }) {
                        Text(stringResource(R.string.storage_cleanup_confirm), color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            dismissButton = {
                if (!confirmed) {
                    TextButton(onClick = ::dismiss) {
                        Text(stringResource(R.string.setting_files_page_cancel_action))
                    }
                }
            },
        )
        else -> Unit
    }
}

@Composable
private fun CloseButton(onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(stringResource(android.R.string.ok)) }
}

@Composable
private fun CleanupDetails(report: StorageCleanupReport, confirmed: Boolean) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        if (confirmed) {
            Text(
                stringResource(R.string.storage_cleanup_freed, report.freedBytes / 1048576.0),
                style = MaterialTheme.typography.titleMedium,
            )
        }
        Text(
            stringResource(
                R.string.storage_cleanup_counts,
                report.conversations, report.nodes, report.moments, report.questions,
                report.memories, report.lorebooks, report.files, report.fileBytes / 1048576.0,
            ),
        )
        if (!confirmed) {
            Text(stringResource(R.string.storage_cleanup_db, report.databaseBytes / 1048576.0))
            Text(
                stringResource(R.string.storage_cleanup_warning),
                modifier = Modifier.padding(top = 12.dp),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
