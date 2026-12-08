package me.rerere.rikkahub.personal.heartbeat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.R

@Composable
internal fun HeartbeatSetupChecklist(
    model: Model?,
    notificationReady: Boolean,
    callOverlayReady: Boolean?,
    fullScreenCallReady: Boolean?,
    privateCallPermissionOem: HeartbeatCallPermissionOem?,
    privateCallPermissionAcknowledged: Boolean,
    privateCallPermissionsStandardReady: Boolean,
    onOpenPrivateCallSettings: () -> Unit,
    onConfirmPrivateCallPermissions: () -> Unit,
    onRevokePrivateCallPermissions: () -> Unit,
    accessibilityReady: Boolean?,
    exactAlarmReady: Boolean,
    batteryOptimizationIgnored: Boolean?,
    onRequestNotifications: () -> Unit,
    onOpenCallOverlaySettings: () -> Unit,
    onOpenFullScreenCallSettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestExactAlarm: () -> Unit,
    onOpenBatterySettings: () -> Unit,
) {
    var showAccessibilityGuide by rememberSaveable { mutableStateOf(false) }
    if (showAccessibilityGuide && accessibilityReady != null) {
        HeartbeatAccessibilityGuide(accessibilityReady, onOpenAccessibilitySettings) {
            showAccessibilityGuide = false
        }
    }

    if (model != null &&
        notificationReady &&
        callOverlayReady != false &&
        fullScreenCallReady != false &&
        (privateCallPermissionOem == null ||
            heartbeatVendorCallPermissionReady(
                privateCallPermissionOem,
                privateCallPermissionsStandardReady,
                privateCallPermissionAcknowledged,
            )) &&
        accessibilityReady != false &&
        exactAlarmReady &&
        batteryOptimizationIgnored == true
    ) {
        return
    }

    HeartbeatGlassSection {
        Text(
            text = stringResource(R.string.heartbeat_setup_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = stringResource(R.string.heartbeat_setup_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        HeartbeatSetupRow(
            title = stringResource(R.string.heartbeat_setup_model_title),
            detail = model?.let {
                stringResource(
                    R.string.heartbeat_setup_model_ready,
                    it.displayName.ifBlank { it.modelId },
                )
            } ?: stringResource(R.string.heartbeat_setup_model_missing),
            status = if (model != null) {
                HeartbeatSetupStatus.READY
            } else {
                HeartbeatSetupStatus.ACTION_REQUIRED
            },
        )
        HeartbeatSetupRow(
            title = stringResource(R.string.heartbeat_setup_notification_title),
            detail = if (notificationReady) {
                stringResource(R.string.heartbeat_setup_permission_ready)
            } else {
                stringResource(R.string.heartbeat_setup_notification_missing)
            },
            status = if (notificationReady) {
                HeartbeatSetupStatus.READY
            } else {
                HeartbeatSetupStatus.ACTION_REQUIRED
            },
            actionLabel = if (notificationReady) null else stringResource(R.string.heartbeat_setup_open_settings),
            onAction = if (notificationReady) null else onRequestNotifications,
        )
        if (callOverlayReady != null) {
            HeartbeatCallPermissionRow(
                title = R.string.heartbeat_setup_call_overlay_title,
                missing = R.string.heartbeat_setup_call_overlay_missing,
                ready = callOverlayReady,
                onOpenSettings = onOpenCallOverlaySettings,
            )
        }
        if (fullScreenCallReady != null) {
            HeartbeatCallPermissionRow(
                title = R.string.heartbeat_setup_full_screen_call_title,
                missing = R.string.heartbeat_setup_full_screen_call_missing,
                ready = fullScreenCallReady,
                onOpenSettings = onOpenFullScreenCallSettings,
            )
        }
        if (privateCallPermissionOem != null) {
            HeartbeatVendorCallPermissionRow(
                oem = privateCallPermissionOem,
                standardPermissionsReady = privateCallPermissionsStandardReady,
                acknowledged = privateCallPermissionAcknowledged,
                onOpenSettings = onOpenPrivateCallSettings,
                onConfirm = onConfirmPrivateCallPermissions,
                onRevoke = onRevokePrivateCallPermissions,
            )
        }
        if (accessibilityReady != null) {
            HeartbeatSetupRow(
                title = stringResource(R.string.heartbeat_setup_accessibility_title),
                detail = stringResource(
                    if (accessibilityReady) R.string.sentinel_permission_ready
                    else R.string.heartbeat_setup_accessibility_missing,
                ),
                status = if (accessibilityReady) HeartbeatSetupStatus.READY else HeartbeatSetupStatus.ACTION_REQUIRED,
                actionLabel = stringResource(R.string.heartbeat_setup_permission_check),
                onAction = { showAccessibilityGuide = true },
            )
        }
        HeartbeatSetupRow(
            title = stringResource(R.string.heartbeat_setup_exact_alarm_title),
            detail = if (exactAlarmReady) {
                stringResource(R.string.heartbeat_setup_permission_ready)
            } else {
                stringResource(R.string.heartbeat_setup_exact_alarm_missing)
            },
            status = if (exactAlarmReady) {
                HeartbeatSetupStatus.READY
            } else {
                HeartbeatSetupStatus.ACTION_REQUIRED
            },
            actionLabel = if (exactAlarmReady) null else stringResource(R.string.heartbeat_setup_open_settings),
            onAction = if (exactAlarmReady) null else onRequestExactAlarm,
        )
        HeartbeatSetupRow(
            title = stringResource(R.string.heartbeat_setup_battery_title),
            detail = when (batteryOptimizationIgnored) {
                true -> stringResource(R.string.heartbeat_setup_battery_ready)
                false -> stringResource(R.string.heartbeat_setup_battery_missing)
                null -> stringResource(R.string.heartbeat_setup_battery_unknown)
            },
            status = when (batteryOptimizationIgnored) {
                true -> HeartbeatSetupStatus.READY
                false -> HeartbeatSetupStatus.ACTION_REQUIRED
                null -> HeartbeatSetupStatus.CHECK_MANUALLY
            },
            actionLabel = if (batteryOptimizationIgnored == true) {
                null
            } else {
                stringResource(R.string.heartbeat_setup_open_settings)
            },
            onAction = if (batteryOptimizationIgnored == true) null else onOpenBatterySettings,
        )
    }
}

@Composable
private fun HeartbeatVendorCallPermissionRow(
    oem: HeartbeatCallPermissionOem,
    standardPermissionsReady: Boolean,
    acknowledged: Boolean,
    onOpenSettings: () -> Unit,
    onConfirm: () -> Unit,
    onRevoke: () -> Unit,
) {
    val (name, guidance) = when (oem) {
        HeartbeatCallPermissionOem.VIVO_IQOO -> R.string.heartbeat_setup_call_oem_vivo to R.string.heartbeat_setup_call_oem_vivo_guidance
        HeartbeatCallPermissionOem.XIAOMI -> R.string.heartbeat_setup_call_oem_xiaomi to R.string.heartbeat_setup_call_oem_xiaomi_guidance
        HeartbeatCallPermissionOem.OPPO_ONEPLUS_REALME -> R.string.heartbeat_setup_call_oem_oppo to R.string.heartbeat_setup_call_oem_oppo_guidance
        HeartbeatCallPermissionOem.HUAWEI_HONOR -> R.string.heartbeat_setup_call_oem_huawei to R.string.heartbeat_setup_call_oem_huawei_guidance
        HeartbeatCallPermissionOem.SAMSUNG -> R.string.heartbeat_setup_call_oem_samsung to R.string.heartbeat_setup_call_oem_samsung_guidance
        HeartbeatCallPermissionOem.PIXEL_AOSP,
        HeartbeatCallPermissionOem.GENERIC
        -> return
    }
    val ready = heartbeatVendorCallPermissionReady(oem, standardPermissionsReady, acknowledged)
    val status = when {
        !standardPermissionsReady -> HeartbeatSetupStatus.ACTION_REQUIRED
        ready -> HeartbeatSetupStatus.READY
        else -> HeartbeatSetupStatus.CHECK_MANUALLY
    }

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = stringResource(R.string.heartbeat_setup_call_private_title),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = when {
                !standardPermissionsReady -> stringResource(R.string.heartbeat_setup_call_private_standard_missing)
                acknowledged -> stringResource(R.string.heartbeat_setup_call_private_acknowledged)
                else -> stringResource(R.string.heartbeat_setup_call_private_guidance, stringResource(name), stringResource(guidance))
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(
                when (status) {
                    HeartbeatSetupStatus.READY -> R.string.heartbeat_setup_call_private_status_ready
                    HeartbeatSetupStatus.ACTION_REQUIRED -> R.string.heartbeat_setup_call_private_status_action
                    HeartbeatSetupStatus.CHECK_MANUALLY -> R.string.heartbeat_setup_call_private_status_check
                    HeartbeatSetupStatus.OPTIONAL -> R.string.heartbeat_setup_status_optional
                },
            ),
            style = MaterialTheme.typography.labelMedium,
            color = when (status) {
                HeartbeatSetupStatus.READY -> MaterialTheme.colorScheme.primary
                HeartbeatSetupStatus.ACTION_REQUIRED -> MaterialTheme.colorScheme.error
                HeartbeatSetupStatus.CHECK_MANUALLY,
                HeartbeatSetupStatus.OPTIONAL
                -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        if (standardPermissionsReady) {
            Row(
                modifier = Modifier.align(Alignment.End),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextButton(onClick = onOpenSettings) {
                    Text(stringResource(R.string.heartbeat_setup_call_private_open_settings))
                }
                TextButton(onClick = if (acknowledged) onRevoke else onConfirm) {
                    Text(
                        stringResource(
                            if (acknowledged) R.string.heartbeat_setup_call_private_revoke
                            else R.string.heartbeat_setup_call_private_confirm,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun HeartbeatCallPermissionRow(title: Int, missing: Int, ready: Boolean, onOpenSettings: () -> Unit) {
    HeartbeatSetupRow(
        title = stringResource(title),
        detail = stringResource(if (ready) R.string.heartbeat_setup_permission_ready else missing),
        status = if (ready) HeartbeatSetupStatus.READY else HeartbeatSetupStatus.OPTIONAL,
        actionLabel = if (ready) null else stringResource(R.string.heartbeat_setup_open_settings),
        onAction = if (ready) null else onOpenSettings,
    )
}

private enum class HeartbeatSetupStatus {
    READY,
    ACTION_REQUIRED,
    CHECK_MANUALLY,
    OPTIONAL,
}

@Composable
private fun HeartbeatSetupRow(
    title: String,
    detail: String,
    status: HeartbeatSetupStatus,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(text = title, color = MaterialTheme.colorScheme.onSurface)
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
            Text(
                text = stringResource(
                    when (status) {
                        HeartbeatSetupStatus.READY -> R.string.heartbeat_setup_status_ready
                        HeartbeatSetupStatus.ACTION_REQUIRED -> R.string.heartbeat_setup_status_action
                        HeartbeatSetupStatus.CHECK_MANUALLY -> R.string.heartbeat_setup_status_check
                        HeartbeatSetupStatus.OPTIONAL -> R.string.heartbeat_setup_status_optional
                    },
                ),
                style = MaterialTheme.typography.labelMedium,
                color = when (status) {
                    HeartbeatSetupStatus.READY -> MaterialTheme.colorScheme.primary
                    HeartbeatSetupStatus.ACTION_REQUIRED -> MaterialTheme.colorScheme.error
                    HeartbeatSetupStatus.CHECK_MANUALLY,
                    HeartbeatSetupStatus.OPTIONAL -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}
