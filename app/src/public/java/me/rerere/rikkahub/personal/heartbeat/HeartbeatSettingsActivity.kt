package me.rerere.rikkahub.personal.heartbeat

import android.app.AlarmManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.key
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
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
                val storedConfig by androidx.compose.runtime.key(currentAssistantId) {
                    assistantStore.config.collectAsStateWithLifecycle()
                }
                val runStatus by assistantStore.runStatus.collectAsStateWithLifecycle()
                val diagnostics by assistantStore.diagnostics.collectAsStateWithLifecycle()
                val sentinelState by assistantStore.sentinelState.collectAsStateWithLifecycle()
                val sentinelDiagnostics by assistantStore.sentinelDiagnostics.collectAsStateWithLifecycle()
                val sentinelAccessibilityReady by SentinelCaptureService.available.collectAsStateWithLifecycle()
                val nextTriggerAt by assistantStore.nextTriggerAt.collectAsStateWithLifecycle()
                var draft by remember(currentAssistantId) {
                    mutableStateOf(storedConfig)
                }
                var promptExpanded by rememberSaveable(currentAssistantId) {
                    mutableStateOf(assistantStore.readPromptExpanded())
                }
                var showSentinelIntervalMismatch by remember(currentAssistantId) {
                    mutableStateOf(storedConfig.sentinelIntervalsExceedHeartbeat())
                }
                var showUnsavedDialog by remember(currentAssistantId) { mutableStateOf(false) }
                val hasUnsavedChanges = hasUnsavedHeartbeatChanges(draft, storedConfig, currentAssistantId)
                BackHandler(enabled = hasUnsavedChanges && !showUnsavedDialog) {
                    showUnsavedDialog = true
                }

                fun applyImmediateChange(updated: HeartbeatConfig, preserveRegularPlan: Boolean = false) {
                    val immediate = immediateHeartbeatSettings(assistantStore.config.value, updated, currentAssistantId)
                    assistantStore.update(immediate)
                    draft = updated.copy(
                        enabled = immediate.enabled,
                        sentinel = updated.sentinel.copy(
                            enabled = immediate.sentinel.enabled,
                            blockedPackages = immediate.sentinel.blockedPackages,
                        ),
                    )
                    HeartbeatScheduler.scheduleNext(
                        this@HeartbeatSettingsActivity, immediate, preserveRegularPlan = preserveRegularPlan,
                    )
                    if (updated.sentinel.enabled && !immediate.sentinel.enabled) showSentinelIntervalMismatch = true
                }

                fun persistManualRunConfig() {
                    val updated = draft.copy(assistantId = currentAssistantId)
                    assistantStore.update(updated)
                    draft = assistantStore.config.value
                    if (updated.sentinelIntervalsExceedHeartbeat()) showSentinelIntervalMismatch = true
                }

                fun saveHeartbeatDraft(finishAfter: Boolean = false) {
                    val previous = assistantStore.config.value
                    val updated = draft.copy(assistantId = currentAssistantId)
                    val normalized = updated.normalized()
                    val onlyAlarmModeChanged = normalized.useAlarmClock != previous.useAlarmClock &&
                        normalized == previous.copy(assistantId = currentAssistantId, useAlarmClock = normalized.useAlarmClock)
                    assistantStore.update(normalized)
                    draft = normalized
                    HeartbeatScheduler.scheduleNext(
                        this@HeartbeatSettingsActivity, normalized, preserveRegularPlan = onlyAlarmModeChanged,
                    )
                    val notice = if (updated == normalized) R.string.heartbeat_saved else R.string.heartbeat_saved_adjusted
                    Toast.makeText(this@HeartbeatSettingsActivity, notice, Toast.LENGTH_SHORT).show()
                    showUnsavedDialog = false
                    if (updated.sentinelIntervalsExceedHeartbeat()) {
                        showSentinelIntervalMismatch = true
                        return
                    }
                    if (normalized.enabled || (normalized.useAlarmClock && !previous.useAlarmClock)) {
                        requestExactAlarmPermissionIfNeeded()
                    }
                    if (finishAfter) finish()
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
                                            applyImmediateChange(draft.copy(
                                                enabled = it,
                                                sentinel = draft.sentinel.copy(enabled = it && draft.sentinel.enabled),
                                            ))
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
                        key(currentAssistantId) { HeartbeatSchedules(currentAssistantId) }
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
                                if (changedEnabled || changedPrivacy) {
                                    applyImmediateChange(updated, preserveRegularPlan = !changedEnabled)
                                } else {
                                    draft = updated
                                }
                            },
                            onResumeObservation = {
                                val current = assistantStore.config.value
                                if (current.sentinel.verifiedVisionKey != draft.sentinel.verifiedVisionKey) {
                                    assistantStore.update(current.copy(
                                        assistantId = currentAssistantId,
                                        sentinel = current.sentinel.copy(verifiedVisionKey = draft.sentinel.verifiedVisionKey),
                                    ))
                                }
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
                            Text(stringResource(R.string.heartbeat_tool_policy_note))
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Button(
                                onClick = { saveHeartbeatDraft() },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.heartbeat_save))
                            }
                            OutlinedButton(
                                onClick = {
                                    persistManualRunConfig()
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
                                    HeartbeatScheduler.triggerReadOnlyTest(
                                        draft = draft,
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
                if (showUnsavedDialog) AlertDialog(
                    onDismissRequest = { showUnsavedDialog = false },
                    title = { Text(stringResource(R.string.heartbeat_unsaved_title)) },
                    text = { Text(stringResource(R.string.heartbeat_unsaved_message)) },
                    confirmButton = {
                        TextButton(onClick = { saveHeartbeatDraft(finishAfter = true) }) {
                            Text(stringResource(R.string.heartbeat_save_and_exit))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { finish() }) {
                            Text(stringResource(R.string.heartbeat_discard))
                        }
                        TextButton(onClick = { showUnsavedDialog = false }) {
                            Text(stringResource(android.R.string.cancel))
                        }
                    },
                )
                if (showSentinelIntervalMismatch) AlertDialog(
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

internal enum class ScheduleRule(val title: String) {
    ONCE("一次"), INTERVAL("固定间隔"), DAILY("每天"), WEEKDAYS("工作日"),
}

private val reminderDate = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
private val nextReminderDate = DateTimeFormatter.ofPattern("M月d日 HH:mm")

private fun HeartbeatSchedulePlan.rule() = when {
    repeatIntervalMinutes != null -> ScheduleRule.INTERVAL
    recurrence == HeartbeatSchedulePlanner.RECURRENCE_DAILY -> ScheduleRule.DAILY
    recurrence == HeartbeatSchedulePlanner.RECURRENCE_WEEKDAYS -> ScheduleRule.WEEKDAYS
    else -> ScheduleRule.ONCE
}

internal fun HeartbeatSchedulePlan.valueFor(rule: ScheduleRule): String {
    val next = wakeAtMillis.minOrNull()?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()) }
    return when (rule) {
        ScheduleRule.INTERVAL -> (repeatIntervalMinutes ?: 30L).toString()
        ScheduleRule.ONCE -> next?.format(reminderDate).orEmpty()
        else -> {
            val minutes = recurrenceTimeMinutes ?: next?.let { it.hour * 60 + it.minute } ?: 480
            "%02d:%02d".format(java.util.Locale.ROOT, minutes / 60, minutes % 60)
        }
    }
}

private fun HeartbeatSchedulePlan.ruleDescription() = when (val rule = rule()) {
    ScheduleRule.INTERVAL -> "每 $repeatIntervalMinutes 分钟"
    ScheduleRule.ONCE -> if (wakeAtMillis.size > 1) "剩余 ${wakeAtMillis.size} 次" else rule.title
    else -> "${rule.title} ${valueFor(rule)}"
}

internal fun HeartbeatSchedulePlan.edited(
    label: String,
    rule: ScheduleRule,
    value: String,
    nowMillis: Long = System.currentTimeMillis(),
): HeartbeatSchedulePlan {
    if (rule == this.rule() && value == valueFor(rule)) return copy(label = label)
    val request = when (rule) {
        ScheduleRule.ONCE -> HeartbeatScheduleRequest(
            mode = HeartbeatSchedulePlanner.MODE_AT,
            at = LocalDateTime.parse(value.replace(' ', 'T')).toString(),
        )
        ScheduleRule.INTERVAL -> HeartbeatScheduleRequest(
            mode = HeartbeatSchedulePlanner.MODE_INTERVAL, intervalMinutes = value.toLong(), repeat = true,
        )
        else -> HeartbeatScheduleRequest(
            mode = HeartbeatSchedulePlanner.MODE_CALENDAR,
            triggerType = HeartbeatSchedulePlanner.TRIGGER_RECURRING,
            time = value,
            recurrence = if (rule == ScheduleRule.DAILY) HeartbeatSchedulePlanner.RECURRENCE_DAILY
                else HeartbeatSchedulePlanner.RECURRENCE_WEEKDAYS,
        )
    }
    val revised = HeartbeatSchedulePlanner().create(request, assistantId, nowMillis)
    val remaining = if (rule == ScheduleRule.ONCE && this.rule() == ScheduleRule.ONCE) wakeAtMillis.sorted().drop(1)
        else emptyList()
    // Settings has no current chat of its own. Only a binding from this plan can be reused.
    return revised.copy(label = label, wakeAtMillis = revised.wakeAtMillis + remaining)
        .withTarget(boundConversationId())
}

@Composable
private fun HeartbeatSchedules(assistantId: String) {
    val context = LocalContext.current
    val store = remember(assistantId) { HeartbeatScheduleStore(context, assistantId) }
    val plans by remember(store) { store.observe() }.collectAsStateWithLifecycle(initialValue = emptyList())
    var editing by remember { mutableStateOf<HeartbeatSchedulePlan?>(null) }
    var deleting by remember { mutableStateOf<HeartbeatSchedulePlan?>(null) }
    fun reschedule() = HeartbeatScheduler.planChanged(context, assistantId)
    fun notice(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    HeartbeatExpandableSection("定时计划") {
        if (plans.isEmpty()) Text("暂无定时计划", color = MaterialTheme.colorScheme.onSurfaceVariant)
        plans.forEach { plan ->
            key(plan.id) {
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${plan.label} · ${plan.ruleDescription()}", style = MaterialTheme.typography.bodyMedium)
                        val next = plan.wakeAtMillis.minOrNull()?.let {
                            Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(nextReminderDate)
                        }
                        Text(
                            if (!plan.enabled) "已停用" else next?.let { "下次 $it" } ?: "暂无下次触发",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = plan.enabled,
                        modifier = Modifier.semantics { contentDescription = "启用${plan.label}" },
                        onCheckedChange = { enabled ->
                            if (store.setEnabled(plan.id, enabled)) {
                                if (editing?.id == plan.id) editing = editing?.copy(enabled = enabled)
                                reschedule()
                            } else if (enabled) notice("计划已过期或已变更，请先修改时间")
                        },
                    )
                    TextButton(
                        onClick = { editing = plan },
                        modifier = Modifier.width(48.dp),
                        contentPadding = PaddingValues(0.dp),
                    ) { Text("修改") }
                    TextButton(
                        onClick = { deleting = plan },
                        modifier = Modifier.width(48.dp),
                        contentPadding = PaddingValues(0.dp),
                    ) { Text("删除", color = MaterialTheme.colorScheme.error) }
                }
                editing?.takeIf { it.id == plan.id }?.let { original ->
                    ScheduleEditor(
                        original = original,
                        cancel = { editing = null },
                        save = { revised ->
                            runCatching { store.save(revised, original.id, expectedPlan = original) }
                                .onSuccess { reschedule() }
                                .onFailure { notice("计划已变更，请重新修改") }
                            editing = null
                        },
                    )
                }
            }
        }
    }
    deleting?.let { plan ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除定时计划？") },
            text = { Text("确定删除“${plan.label}”？") },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    if (store.delete(plan.id)) reschedule()
                    if (editing?.id == plan.id) editing = null
                    deleting = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
}

@Composable
private fun ScheduleEditor(
    original: HeartbeatSchedulePlan,
    cancel: () -> Unit,
    save: (HeartbeatSchedulePlan) -> Unit,
) {
    var label by remember { mutableStateOf(original.label) }
    var rule by remember { mutableStateOf(original.rule()) }
    var value by remember(rule) { mutableStateOf(original.valueFor(rule)) }
    var menu by remember { mutableStateOf(false) }
    var invalid by remember(rule, value) { mutableStateOf(false) }
    val hint = when (rule) {
        ScheduleRule.ONCE -> "下次时间（年-月-日 时:分）"
        ScheduleRule.INTERVAL -> "间隔（分钟）"
        else -> "时间（HH:mm）"
    }
    OutlinedTextField(
        value = label,
        onValueChange = { label = it.take(120) },
        label = { Text("标题") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        colors = heartbeatTextFieldColors(),
    )
    Box {
        OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth()) {
            Text("重复 · ${rule.title}  ▾")
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            ScheduleRule.entries.forEach { option ->
                DropdownMenuItem(text = { Text(option.title) }, onClick = {
                    rule = option
                    menu = false
                })
            }
        }
    }
    OutlinedTextField(
        value = value,
        onValueChange = { value = it },
        label = { Text(hint) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        isError = invalid,
        keyboardOptions = KeyboardOptions(keyboardType = if (rule == ScheduleRule.INTERVAL) KeyboardType.Number else KeyboardType.Text),
        colors = heartbeatTextFieldColors(),
    )
    if (invalid) Text(
        when (rule) {
            ScheduleRule.ONCE -> "请输入未来时间，例如 2028-01-31 08:30"
            ScheduleRule.INTERVAL -> "请输入有效的正整数分钟数"
            else -> "请输入有效时间，例如 08:30"
        },
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = cancel) { Text("取消") }
        Button(enabled = label.isNotBlank() && value.isNotBlank(), onClick = {
            val edited = runCatching { original.edited(label.trim(), rule, value.trim()) }.getOrNull()
            if (edited == null) invalid = true else save(edited)
        }) { Text("保存") }
    }
}
