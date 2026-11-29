package me.rerere.rikkahub.personal.heartbeat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import java.text.DateFormat
import java.util.Date

@Composable
internal fun HeartbeatCurrentDiagnosticsSection(
    runStatus: HeartbeatRunStatus,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        HeartbeatInfoRow(
            label = stringResource(R.string.heartbeat_run_status_label),
            value = runStatus.phase.displayText(),
        )
        if (runStatus.reason != HeartbeatRunReason.NONE) {
            HeartbeatInfoRow(
                label = stringResource(R.string.heartbeat_run_reason_label),
                value = runStatus.reason.displayText(),
            )
        }
        runStatus.triggerSource?.takeIf(String::isNotBlank)?.let { source ->
            HeartbeatInfoRow(
                label = stringResource(R.string.heartbeat_trigger_source_label),
                value = source,
            )
        }
        runStatus.updatedAtMillis?.let { updatedAt ->
            HeartbeatInfoRow(
                label = stringResource(R.string.heartbeat_run_updated_at_label),
                value = formatTimestamp(updatedAt),
            )
        }
        runStatus.durationMillis?.let { duration ->
            HeartbeatInfoRow(
                label = stringResource(R.string.heartbeat_run_duration_label),
                value = formatDuration(duration),
            )
        }
        runStatus.detail?.takeIf(String::isNotBlank)?.let { detail ->
            HeartbeatInfoRow(
                label = stringResource(R.string.heartbeat_run_detail_label),
                value = detail,
            )
        }
    }
}

@Composable
internal fun HeartbeatHistoryDiagnosticsSection(
    diagnostics: HeartbeatRunDiagnostics,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        HeartbeatInfoRow(
            label = stringResource(R.string.heartbeat_last_success_label),
            value = diagnostics.lastSuccessfulRunAtMillis?.let(::formatTimestamp)
                ?: stringResource(R.string.heartbeat_no_record),
        )
        HeartbeatInfoRow(
            label = stringResource(R.string.heartbeat_last_failure_label),
            value = diagnostics.lastFailureAtMillis?.let(::formatTimestamp)
                ?: stringResource(R.string.heartbeat_no_record),
        )
        diagnostics.lastFailureReason?.let { reason ->
            HeartbeatInfoRow(
                label = stringResource(R.string.heartbeat_last_failure_reason_label),
                value = reason.displayText(),
            )
        }
        diagnostics.lastFailureDetail?.takeIf(String::isNotBlank)?.let { detail ->
            HeartbeatInfoRow(
                label = stringResource(R.string.heartbeat_last_failure_detail_label),
                value = detail,
            )
        }
        HeartbeatInfoRow(
            label = stringResource(R.string.heartbeat_consecutive_failures_label),
            value = diagnostics.consecutiveFailures.toString(),
        )
        if (diagnostics.consecutiveFailures >= 3) {
            HeartbeatDiagnosticBubble {
                Text(
                    text = stringResource(R.string.heartbeat_repeated_failure_hint),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        diagnostics.nextRetryAtMillis?.let { retryAt ->
            HeartbeatInfoRow(
                label = stringResource(R.string.heartbeat_next_retry_label),
                value = formatTimestamp(retryAt),
            )
        }
        diagnostics.lastRunDurationMillis?.let { duration ->
            HeartbeatInfoRow(
                label = stringResource(R.string.heartbeat_last_run_duration_label),
                value = formatDuration(duration),
            )
        }
        diagnostics.lastStateRecoveryAtMillis?.let { recoveredAt ->
            HeartbeatInfoRow(
                label = stringResource(R.string.heartbeat_state_recovered_label),
                value = buildString {
                    append(diagnostics.lastStateRecoveryArea.orEmpty())
                    if (isNotEmpty()) append(" · ")
                    append(formatTimestamp(recoveredAt))
                },
            )
        }
        diagnostics.lastAiResponse?.let { HeartbeatResponseStats(it, R.string.heartbeat_ai_response_usage) }
    }
}

@Composable
internal fun HeartbeatInfoRow(
    label: String,
    value: String,
) {
    HeartbeatDiagnosticBubble {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = androidx.compose.ui.Alignment.Top,
        ) {
            Text(
                text = label,
                modifier = Modifier.width(112.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
internal fun HeartbeatDiagnosticBubble(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            content = content,
        )
    }
}

@Composable
private fun HeartbeatRunPhase.displayText(): String = stringResource(
    when (this) {
        HeartbeatRunPhase.IDLE -> R.string.heartbeat_status_idle
        HeartbeatRunPhase.QUEUED -> R.string.heartbeat_status_queued
        HeartbeatRunPhase.RUNNING -> R.string.heartbeat_status_running
        HeartbeatRunPhase.SENT -> R.string.heartbeat_status_sent
        HeartbeatRunPhase.PASS -> R.string.heartbeat_status_pass
        HeartbeatRunPhase.SKIPPED_PENDING_USER -> R.string.heartbeat_status_pending_user
        HeartbeatRunPhase.SKIPPED_BUSY -> R.string.heartbeat_status_busy
        HeartbeatRunPhase.SKIPPED_NO_MODEL -> R.string.heartbeat_status_no_model
        HeartbeatRunPhase.SKIPPED_DISABLED -> R.string.heartbeat_status_disabled
        HeartbeatRunPhase.TIMED_OUT -> R.string.heartbeat_status_timed_out
        HeartbeatRunPhase.CANCELLED -> R.string.heartbeat_status_cancelled
        HeartbeatRunPhase.FAILED -> R.string.heartbeat_status_failed
        HeartbeatRunPhase.TESTED -> R.string.heartbeat_status_tested
    },
)

@Composable
internal fun HeartbeatRunReason.displayText(): String = stringResource(
    when (this) {
        HeartbeatRunReason.NONE -> R.string.heartbeat_reason_none
        HeartbeatRunReason.MESSAGE_SENT -> R.string.heartbeat_reason_message_sent
        HeartbeatRunReason.MODEL_DECIDED_PASS -> R.string.heartbeat_reason_model_pass
        HeartbeatRunReason.NOVELTY_FILTERED -> R.string.heartbeat_reason_novelty_filtered
        HeartbeatRunReason.READ_ONLY_TEST -> R.string.heartbeat_reason_read_only_test
        HeartbeatRunReason.READ_ONLY_WOULD_SEND -> R.string.heartbeat_reason_read_only_would_send
        HeartbeatRunReason.USER_REPLY_PENDING -> R.string.heartbeat_reason_user_reply_pending
        HeartbeatRunReason.USER_RETURNED -> R.string.heartbeat_reason_user_returned
        HeartbeatRunReason.VOICE_CALL_ACTIVE -> R.string.heartbeat_reason_voice_call_active
        HeartbeatRunReason.CONVERSATION_BUSY -> R.string.heartbeat_reason_conversation_busy
        HeartbeatRunReason.HEARTBEAT_ALREADY_RUNNING -> R.string.heartbeat_reason_already_running
        HeartbeatRunReason.MINIMUM_INTERVAL -> R.string.heartbeat_reason_minimum_interval
        HeartbeatRunReason.NO_MODEL -> R.string.heartbeat_reason_no_model
        HeartbeatRunReason.DISABLED -> R.string.heartbeat_reason_disabled
        HeartbeatRunReason.TIMEOUT -> R.string.heartbeat_reason_timeout
        HeartbeatRunReason.REQUEST_TIMEOUT -> R.string.heartbeat_reason_request_timeout
        HeartbeatRunReason.SERVICE_REQUEST_TIMEOUT -> R.string.heartbeat_reason_service_request_timeout
        HeartbeatRunReason.NETWORK_TIMEOUT -> R.string.heartbeat_reason_network_timeout
        HeartbeatRunReason.NETWORK_UNAVAILABLE -> R.string.heartbeat_reason_network_unavailable
        HeartbeatRunReason.NETWORK_TRANSPORT_FAILURE -> R.string.heartbeat_reason_network_transport_failure
        HeartbeatRunReason.SECURE_CONNECTION_FAILURE -> R.string.heartbeat_reason_secure_connection_failure
        HeartbeatRunReason.CONTENT_POLICY_REJECTED -> R.string.heartbeat_reason_content_policy_rejected
        HeartbeatRunReason.REQUEST_REJECTED -> R.string.heartbeat_reason_request_rejected
        HeartbeatRunReason.AUTHENTICATION_FAILED -> R.string.heartbeat_reason_authentication_failed
        HeartbeatRunReason.PAYMENT_REQUIRED -> R.string.heartbeat_reason_payment_required
        HeartbeatRunReason.ACCESS_DENIED -> R.string.heartbeat_reason_access_denied
        HeartbeatRunReason.RESOURCE_NOT_FOUND -> R.string.heartbeat_reason_resource_not_found
        HeartbeatRunReason.REQUEST_TOO_LARGE -> R.string.heartbeat_reason_request_too_large
        HeartbeatRunReason.RATE_LIMITED -> R.string.heartbeat_reason_rate_limited
        HeartbeatRunReason.SERVER_ERROR -> R.string.heartbeat_reason_server_error
        HeartbeatRunReason.HTTP_ERROR -> R.string.heartbeat_reason_http_error
        HeartbeatRunReason.STORAGE_FAILURE -> R.string.heartbeat_reason_storage_failure
        HeartbeatRunReason.TOOL_EXECUTION_FAILURE -> R.string.heartbeat_reason_tool_failure
        HeartbeatRunReason.SERVICE_START_FAILURE -> R.string.heartbeat_reason_service_start_failure
        HeartbeatRunReason.GENERATION_FAILURE -> R.string.heartbeat_reason_generation_failure
        HeartbeatRunReason.CANCELLED -> R.string.heartbeat_reason_cancelled
        HeartbeatRunReason.TARGET_CHANGED -> R.string.heartbeat_reason_target_changed
        HeartbeatRunReason.STATE_RECOVERED -> R.string.heartbeat_reason_state_recovered
    },
)

private fun formatTimestamp(timestampMillis: Long): String =
    DateFormat.getDateTimeInstance().format(Date(timestampMillis))

private fun formatDuration(durationMillis: Long): String = when {
    durationMillis < 1_000L -> "${durationMillis}ms"
    durationMillis < 60_000L -> "${durationMillis / 1_000L}s"
    else -> "${durationMillis / 60_000L}m ${durationMillis % 60_000L / 1_000L}s"
}
