package me.rerere.rikkahub.personal.heartbeat

import android.app.AlarmManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.EXTRA_ANSWER_HEARTBEAT_CALL
import me.rerere.rikkahub.service.EXTRA_ANSWER_HEARTBEAT_TOKEN
import me.rerere.rikkahub.service.VoiceCallInviteDeadlines
import me.rerere.rikkahub.service.VoiceCallNotifications
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionNotification
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.chat.HeartbeatIncomingCallBanner
import org.koin.android.ext.android.inject
import java.text.DateFormat
import java.util.Date

internal fun resolveHeartbeatSettingsAssistant(
    settings: me.rerere.rikkahub.data.datastore.Settings,
    assistantId: String?,
) =
    assistantId?.let { id -> settings.assistants.firstOrNull { it.id.toString() == id } }
        ?: settings.getCurrentAssistant()

class HeartbeatSettingsActivity : ComponentActivity() {
    companion object {
        const val EXTRA_ASSISTANT_ID = "heartbeat_assistant_id"
    }

    private val settingsStore: SettingsStore by inject()
    private val chatService: ChatService by inject()
    private var activeAssistantStore: HeartbeatConfigStore? = null
    private var requestedAssistantId by mutableStateOf<String?>(null)
    private var noticeAssistantIdToClear: String? = null
    private var exactAlarmAllowed by mutableStateOf(true)
    private var callOverlayAllowed by mutableStateOf(false)
    private var fullScreenCallAllowed by mutableStateOf(false)
    private var batteryOptimizationIgnored by mutableStateOf<Boolean?>(null)
    private val callPermissionOem = detectHeartbeatCallPermissionOem(Build.MANUFACTURER, Build.BRAND)
    private val callPermissionAcknowledgements by lazy { HeartbeatCallPermissionAcknowledgements(this) }
    private var callPermissionManuallyConfirmed by mutableStateOf(false)

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setRequestedAssistant(intent)
        enableEdgeToEdge()
        refreshSetupChecks()
        setContent {
            RikkahubTheme {
                val notificationPermissionState = rememberPermissionState(
                    permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        setOf(PermissionNotification)
                    } else {
                        emptySet()
                    },
                )
                PermissionManager(permissionState = notificationPermissionState)
                val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
                val currentAssistant = resolveHeartbeatSettingsAssistant(settings, requestedAssistantId)
                val currentModel = settings.findModelById(currentAssistant.chatModelId ?: settings.chatModelId)
                val currentAssistantId = currentAssistant.id.toString()
                val assistantStore = remember(currentAssistantId) {
                    activeAssistantStore?.close()
                    HeartbeatConfigStore(
                        this@HeartbeatSettingsActivity,
                        assistantId = currentAssistantId,
                        observeChanges = true,
                    ).also { activeAssistantStore = it }
                }
                val storedConfig by assistantStore.config.collectAsStateWithLifecycle()
                val runStatus by assistantStore.runStatus.collectAsStateWithLifecycle()
                val diagnostics by assistantStore.diagnostics.collectAsStateWithLifecycle()
                val sentinelState by assistantStore.sentinelState.collectAsStateWithLifecycle()
                val sentinelDiagnostics by assistantStore.sentinelDiagnostics.collectAsStateWithLifecycle()
                val sentinelAccessibilityReady by SentinelCaptureService.available.collectAsStateWithLifecycle()
                val nextTriggerAt by assistantStore.nextTriggerAt.collectAsStateWithLifecycle()
                var draft by remember(currentAssistantId, storedConfig) {
                    mutableStateOf(storedConfig)
                }
                var promptExpanded by rememberSaveable(currentAssistantId) {
                    mutableStateOf(assistantStore.readPromptExpanded())
                }
                var showSentinelIntervalMismatch by remember(currentAssistantId) {
                    mutableStateOf(storedConfig.sentinelIntervalsExceedHeartbeat())
                }
                val visibleRunStatus = runStatus.takeIf {
                    it.assistantId == currentAssistantId
                } ?: HeartbeatRunStatus()
                val voiceCallsEnabled = LocalToolOption.VoiceCall in currentAssistant.localTools
                val vendorCallPermissionOem = callPermissionOem.takeIf {
                    voiceCallsEnabled && it.requiresManualCallPermissionConfirmation()
                }
                val standardCallPermissionsReady = notificationPermissionState.allPermissionsGranted &&
                    (!voiceCallsEnabled || callOverlayAllowed) &&
                    (!voiceCallsEnabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || fullScreenCallAllowed)
                val nextTrigger = nextTriggerAt?.let { triggerAt ->
                    DateFormat.getDateTimeInstance().format(Date(triggerAt))
                } ?: stringResource(R.string.heartbeat_not_scheduled)

                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    contentColor = MaterialTheme.colorScheme.onBackground,
                    topBar = {
                        Box {
                            TopAppBar(
                                colors = TopAppBarDefaults.topAppBarColors(
                                    containerColor = MaterialTheme.colorScheme.background,
                                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                                ),
                                title = {
                                    Text(
                                        text = stringResource(R.string.heartbeat_settings_title),
                                        style = MaterialTheme.typography.headlineMedium,
                                    )
                                },
                                actions = {
                                    Switch(
                                        checked = draft.enabled,
                                        onCheckedChange = {
                                            val updated = draft.copy(enabled = it, sentinel = draft.sentinel.copy(enabled = it && draft.sentinel.enabled), assistantId = currentAssistantId)
                                            val normalized = updated.normalized()
                                            draft = normalized
                                            assistantStore.update(normalized)
                                            HeartbeatScheduler.scheduleNext(this@HeartbeatSettingsActivity, normalized)
                                            if (updated.sentinelIntervalsExceedHeartbeat()) showSentinelIntervalMismatch = true
                                        },
                                    )
                                },
                            )
                            CompositionLocalProvider(LocalSettings provides settings) {
                                SettingsIncomingCall(Modifier.align(Alignment.TopCenter))
                            }
                        }
                    },
                ) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .padding(16.dp)
                            .verticalScroll(rememberScrollState())
                            .imePadding(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        HeartbeatGlassSection {
                            HeartbeatInfoRow(
                                label = stringResource(R.string.heartbeat_current_assistant_label),
                                value = currentAssistant.name,
                            )
                            HeartbeatInfoRow(
                                label = stringResource(R.string.heartbeat_next_trigger_label),
                                value = nextTrigger,
                            )
                            if (visibleRunStatus.phase == HeartbeatRunPhase.QUEUED ||
                                visibleRunStatus.phase == HeartbeatRunPhase.RUNNING
                            ) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                        HeartbeatSetupChecklist(
                            model = currentModel,
                            notificationReady = notificationPermissionState.allPermissionsGranted,
                            callOverlayReady = callOverlayAllowed.takeIf { LocalToolOption.VoiceCall in currentAssistant.localTools },
                            fullScreenCallReady = fullScreenCallAllowed.takeIf {
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                                    LocalToolOption.VoiceCall in currentAssistant.localTools
                            },
                            privateCallPermissionOem = vendorCallPermissionOem,
                            privateCallPermissionAcknowledged = callPermissionManuallyConfirmed,
                            privateCallPermissionsStandardReady = standardCallPermissionsReady,
                            onOpenPrivateCallSettings = { openPrivateCallPermissionSettings(callPermissionOem) },
                            onConfirmPrivateCallPermissions = {
                                if (standardCallPermissionsReady &&
                                    callPermissionAcknowledgements.setAcknowledged(callPermissionOem, true)
                                ) {
                                    callPermissionManuallyConfirmed = true
                                }
                            },
                            onRevokePrivateCallPermissions = {
                                if (callPermissionAcknowledgements.setAcknowledged(callPermissionOem, false)) {
                                    callPermissionManuallyConfirmed = false
                                }
                            },
                            accessibilityReady = sentinelAccessibilityReady.takeIf {
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                            },
                            exactAlarmReady = exactAlarmAllowed,
                            batteryOptimizationIgnored = batteryOptimizationIgnored,
                            onRequestNotifications = notificationPermissionState::requestPermissions,
                            onOpenCallOverlaySettings = {
                                openCallPermissionSettings(
                                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
                                )
                            },
                            onOpenFullScreenCallSettings = {
                                openCallPermissionSettings(
                                    VoiceCallNotifications.buildFullScreenIntentSettingsIntent(this@HeartbeatSettingsActivity),
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                                )
                            },
                            onOpenAccessibilitySettings = {
                                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            },
                            onRequestExactAlarm = ::requestExactAlarmPermissionIfNeeded,
                            onOpenBatterySettings = ::openBatteryOptimizationSettings,
                        )
                        HeartbeatExpandableSection(stringResource(R.string.heartbeat_diagnostics_title)) {
                            HeartbeatCurrentDiagnosticsSection(visibleRunStatus)
                            HeartbeatHistoryDiagnosticsSection(diagnostics)
                            if (assistantStore.isGoodNightActive()) {
                                Text(
                                    stringResource(
                                        R.string.heartbeat_goodnight_on,
                                        assistantStore.goodNightNoUsageRuns(),
                                    ),
                                )
                            } else {
                                Text(stringResource(R.string.heartbeat_goodnight_off))
                            }
                        }
                        HeartbeatExpandableSection(stringResource(R.string.sentinel_diagnostics_title)) {
                            SentinelDiagnosticsSection(sentinelDiagnostics, sentinelState, assistantStore.readRegularTriggerAt(), storedConfig.sentinel.enabled)
                        }
                        HeartbeatExpandableSection(
                            title = stringResource(R.string.heartbeat_prompt_label),
                            expandedState = promptExpanded,
                            onExpandedChange = { expanded ->
                                promptExpanded = expanded
                                assistantStore.recordPromptExpanded(expanded)
                            },
                        ) {
                            OutlinedTextField(
                                value = draft.heartbeatPrompt,
                                onValueChange = { draft = draft.copy(heartbeatPrompt = it) },
                                placeholder = {
                                    Text(
                                        text = stringResource(if (draft.sentinel.enabled) R.string.sentinel_prompt_example else R.string.heartbeat_prompt_placeholder),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                    )
                                },
                                supportingText = { Text(stringResource(R.string.heartbeat_prompt_fixed_rule)) },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 4,
                                maxLines = 10,
                                shape = RoundedCornerShape(18.dp),
                                colors = heartbeatTextFieldColors(),
                            )
                        }

                        SentinelSettingsSection(
                            config = draft, settings = settings, assistant = currentAssistant, state = sentinelState,
                            onChange = { updated ->
                                val changedEnabled = updated.sentinel.enabled != draft.sentinel.enabled
                                val changedPrivacy = updated.sentinel.blockedPackages != draft.sentinel.blockedPackages
                                draft = updated
                                if (changedEnabled || changedPrivacy) {
                                    assistantStore.update(updated.copy(assistantId = currentAssistantId))
                                    HeartbeatScheduler.scheduleNext(this@HeartbeatSettingsActivity, updated.copy(assistantId = currentAssistantId), preserveRegularPlan = !changedEnabled)
                                }
                            },
                            onResumeObservation = {
                                assistantStore.update(draft.copy(assistantId = currentAssistantId))
                                assistantStore.updateSentinelState { it.copy(pauseReason = null).invalidate() }
                            },
                        )
                        HeartbeatExpandableSection(stringResource(R.string.heartbeat_runtime_settings_title)) {
                            NumberField(
                                label = stringResource(R.string.heartbeat_min_interval),
                                value = draft.minIntervalMinutes,
                                onValueChange = { draft = draft.copy(minIntervalMinutes = it) },
                            )
                            NumberField(
                                label = stringResource(R.string.heartbeat_max_interval),
                                value = draft.maxIntervalMinutes,
                                onValueChange = { draft = draft.copy(maxIntervalMinutes = it) },
                            )
                            NumberField(
                                label = stringResource(R.string.heartbeat_timeout),
                                value = draft.generationTimeoutSeconds,
                                onValueChange = { draft = draft.copy(generationTimeoutSeconds = it) },
                            )
                            NumberField(
                                label = stringResource(R.string.heartbeat_max_steps),
                                value = draft.maxToolSteps,
                                onValueChange = { draft = draft.copy(maxToolSteps = it) },
                            )
                            ToggleRow(
                                label = stringResource(R.string.heartbeat_use_alarm_clock),
                                checked = draft.useAlarmClock,
                                onCheckedChange = { draft = draft.copy(useAlarmClock = it) },
                            )
                            Text(
                                stringResource(R.string.heartbeat_use_alarm_clock_description),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (draft.normalized() != draft) {
                                Text(
                                    text = stringResource(R.string.heartbeat_config_adjustment_warning),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }

                        HeartbeatGlassSection {
                            ToggleRow(
                                label = stringResource(R.string.heartbeat_allow_low_risk_writes),
                                checked = draft.allowLowRiskWrites,
                                onCheckedChange = { draft = draft.copy(allowLowRiskWrites = it) },
                            )
                            Text(stringResource(R.string.heartbeat_tool_policy_note))
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Button(
                                onClick = {
                                    val updated = draft.copy(assistantId = currentAssistantId)
                                    val normalized = updated.normalized()
                                    val onlyAlarmModeChanged = normalized.useAlarmClock != storedConfig.useAlarmClock &&
                                        normalized == storedConfig.copy(useAlarmClock = normalized.useAlarmClock)
                                    draft = normalized
                                    assistantStore.update(normalized)
                                    HeartbeatScheduler.scheduleNext(
                                        this@HeartbeatSettingsActivity,
                                        normalized,
                                        preserveRegularPlan = onlyAlarmModeChanged,
                                    )
                                    if (updated.sentinelIntervalsExceedHeartbeat()) showSentinelIntervalMismatch = true
                                    if (normalized.enabled || (normalized.useAlarmClock && !storedConfig.useAlarmClock)) {
                                        requestExactAlarmPermissionIfNeeded()
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.heartbeat_save))
                            }
                            OutlinedButton(
                                onClick = {
                                    assistantStore.update(draft.copy(assistantId = currentAssistantId))
                                    if (draft.sentinelIntervalsExceedHeartbeat()) showSentinelIntervalMismatch = true
                                    HeartbeatScheduler.triggerNow(
                                        context = this@HeartbeatSettingsActivity,
                                        assistantId = currentAssistantId,
                                    )
                                },
                                enabled = draft.enabled,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.heartbeat_trigger_now))
                            }
                        }
                        HeartbeatGlassSection {
                            Text(
                                text = stringResource(R.string.heartbeat_read_only_test_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = stringResource(R.string.heartbeat_read_only_test_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(
                                onClick = {
                                    assistantStore.update(draft.copy(assistantId = currentAssistantId))
                                    if (draft.sentinelIntervalsExceedHeartbeat()) showSentinelIntervalMismatch = true
                                    HeartbeatScheduler.triggerReadOnlyTest(
                                        context = this@HeartbeatSettingsActivity,
                                        assistantId = currentAssistantId,
                                    )
                                },
                                enabled = draft.enabled &&
                                    visibleRunStatus.phase != HeartbeatRunPhase.QUEUED &&
                                    visibleRunStatus.phase != HeartbeatRunPhase.RUNNING,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.heartbeat_read_only_test))
                            }
                        }
                    }
                }
                if (showSentinelIntervalMismatch) androidx.compose.material3.AlertDialog(
                    onDismissRequest = { showSentinelIntervalMismatch = false },
                    title = { Text(stringResource(R.string.sentinel_interval_mismatch_title)) },
                    text = { Text(stringResource(R.string.sentinel_interval_mismatch_blocked)) },
                    confirmButton = {
                        TextButton(onClick = { showSentinelIntervalMismatch = false }) {
                            Text(stringResource(R.string.sentinel_interval_mismatch_ack))
                        }
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSetupChecks()
        noticeAssistantIdToClear?.let { assistantId ->
            SentinelReadiness.clearPendingNotice(this, assistantId)
            noticeAssistantIdToClear = null
        }
        lifecycleScope.launch(Dispatchers.IO) {
            HeartbeatScheduler.sync(applicationContext)
        }
    }

    @Composable
    private fun SettingsIncomingCall(modifier: Modifier) {
        val activeInvitation by VoiceCallInviteDeadlines.heartbeatInvitation.collectAsStateWithLifecycle()
        val invitation = activeInvitation ?: return
        val token = invitation.notificationAnswerToken ?: return
        if (VoiceCallInviteDeadlines.ownsHeartbeatAnswer(invitation.id)) return
        HeartbeatIncomingCallBanner(
            invitation = invitation,
            onAnswer = {
                startActivity(Intent(this, RouteActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(EXTRA_ANSWER_HEARTBEAT_CALL, invitation.id)
                    putExtra(EXTRA_ANSWER_HEARTBEAT_TOKEN, token)
                })
            },
            onDecline = { chatService.declineHeartbeatVoiceCall(invitation.id) },
            modifier = modifier,
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        setRequestedAssistant(intent)
    }

    private fun setRequestedAssistant(intent: Intent) {
        requestedAssistantId = intent.getStringExtra(EXTRA_ASSISTANT_ID)
        noticeAssistantIdToClear = requestedAssistantId
    }

    private fun refreshSetupChecks() {
        exactAlarmAllowed = canScheduleExactAlarms()
        batteryOptimizationIgnored = isIgnoringBatteryOptimizations()
        callOverlayAllowed = Settings.canDrawOverlays(this)
        fullScreenCallAllowed = VoiceCallNotifications.canUseFullScreenIntent(this)
        callPermissionManuallyConfirmed = callPermissionAcknowledgements.isAcknowledged(callPermissionOem)
    }

    private fun openCallPermissionSettings(intent: Intent, fallback: Intent) {
        openFirstAvailableSettingsPage(listOf(
            intent,
            fallback,
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_SETTINGS),
        ))
    }

    private fun openPrivateCallPermissionSettings(oem: HeartbeatCallPermissionOem) {
        val candidates = heartbeatCallPermissionIntentCandidates(oem).map { spec ->
            Intent(spec.action).apply {
                spec.packageName?.let(::setPackage)
                if (spec.className != null) setClassName(requireNotNull(spec.packageName), spec.className)
                if (spec.applicationDetailsFallback) data = Uri.parse("package:$packageName")
                spec.extraPackageNameKey?.let { putExtra(it, packageName) }
            }
        }
        openFirstAvailableSettingsPage(candidates)
    }

    private fun openFirstAvailableSettingsPage(candidates: List<Intent>) {
        var remaining = candidates
        while (remaining.isNotEmpty()) {
            val target = firstResolvableHeartbeatSettingsRoute(remaining) {
                runCatching { it.resolveActivity(packageManager) != null }.getOrDefault(false)
            } ?: break
            if (runCatching { startActivity(target) }.isSuccess) return
            remaining = remaining.dropWhile { it !== target }.drop(1)
        }
        runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
    }

    private fun canScheduleExactAlarms(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    }

    private fun isIgnoringBatteryOptimizations(): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return runCatching {
            getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        }.getOrNull()
    }

    private fun requestExactAlarmPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val alarmManager = getSystemService(AlarmManager::class.java)
        if (alarmManager.canScheduleExactAlarms()) return
        startActivity(
            Intent(
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:$packageName"),
            ),
        )
    }

    private fun openBatteryOptimizationSettings() {
        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    override fun onDestroy() {
        activeAssistantStore?.close()
        super.onDestroy()
    }

}

@androidx.compose.runtime.Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun heartbeatTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = MaterialTheme.colorScheme.onSurface,
    unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
    focusedLabelColor = MaterialTheme.colorScheme.primary,
    unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    focusedSupportingTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
    unfocusedSupportingTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
    cursorColor = MaterialTheme.colorScheme.primary,
    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    focusedBorderColor = MaterialTheme.colorScheme.primary,
    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
)
