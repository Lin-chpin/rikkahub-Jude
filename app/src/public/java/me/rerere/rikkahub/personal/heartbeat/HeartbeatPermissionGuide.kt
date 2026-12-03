package me.rerere.rikkahub.personal.heartbeat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R

internal enum class HeartbeatSetupPermission(val title: Int) {
    FULL_SCREEN_CALL(R.string.heartbeat_setup_full_screen_call_title),
    ACCESSIBILITY(R.string.heartbeat_setup_accessibility_title),
}

@Composable
internal fun HeartbeatPermissionGuide(
    permission: HeartbeatSetupPermission,
    ready: Boolean,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(permission.title)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (permission) {
                    HeartbeatSetupPermission.FULL_SCREEN_CALL -> {
                        if (ready) Text(stringResource(R.string.heartbeat_setup_permission_ready))
                        Text(stringResource(R.string.heartbeat_setup_full_screen_call_missing))
                        if (!ready) {
                            TextButton(onClick = onOpenSettings) {
                                Text(stringResource(R.string.heartbeat_setup_open_settings))
                            }
                        }
                    }
                    HeartbeatSetupPermission.ACCESSIBILITY -> SentinelAccessibilityGuide(ready, onOpenSettings)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.heartbeat_setup_permission_close))
            }
        },
    )
}
