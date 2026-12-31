package me.rerere.rikkahub.local

import android.app.Application
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.datastore.SettingsStore
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import me.rerere.rikkahub.personal.heartbeat.McpBackgroundPollingRunner
import me.rerere.rikkahub.personal.heartbeat.McpPollingDiagnostics
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.personal.heartbeat.HeartbeatConfigStore
import me.rerere.rikkahub.personal.heartbeat.HeartbeatForegroundService
import me.rerere.rikkahub.personal.heartbeat.HeartbeatNotifications
import me.rerere.rikkahub.personal.heartbeat.HeartbeatScheduleStore
import me.rerere.rikkahub.personal.heartbeat.HeartbeatScheduleTool
import me.rerere.rikkahub.personal.heartbeat.HeartbeatScheduler
import me.rerere.rikkahub.personal.heartbeat.HeartbeatSettingsActivity
import me.rerere.rikkahub.personal.heartbeat.HeartbeatUserActivity
import me.rerere.rikkahub.personal.heartbeat.SentinelReadiness
import me.rerere.rikkahub.personal.heartbeat.cleanupLegacySentinelImages
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.rikkahub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkahub.ui.components.ui.icons.HeartIcon
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

/**
 * Public distribution boundary.
 *
 * English mode remains a personal-only integration; the heartbeat is now part of public.
 */
object LocalBuildIntegration {
    private lateinit var polling: McpBackgroundPollingRunner
    private val heartbeatScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun diagnosticsSnapshot(context: Context): JsonElement {
        val rootStore = HeartbeatConfigStore(context)
        val configs = try {
            rootStore.readAllConfigs()
        } finally {
            rootStore.close()
        }
        return buildJsonObject {
            put("mcpPolling", McpPollingDiagnostics.snapshot())
            val schedules = HeartbeatScheduleStore(context).planOwners().flatMap { HeartbeatScheduleStore(context, it).list() }
            put("heartbeatSchedules", me.rerere.rikkahub.personal.heartbeat.scheduleSnapshot(schedules))
            put("heartbeat_config_count", configs.size)
            put("assistants", buildJsonArray {
                configs.forEachIndexed { index, config ->
                    val store = HeartbeatConfigStore(context, config.assistantId)
                    try {
                        val state = store.readSentinelState()
                        val heartbeat = store.readDiagnostics()
                        val runStatus = store.readRunStatus()
                        val sentinel = store.readSentinelDiagnostics()
                        add(buildJsonObject {
                            put("index", index + 1)
                            put("heartbeat_enabled", config.enabled)
                            put("use_alarm_clock", config.useAlarmClock)
                            put("heartbeat_min_interval_minutes", config.minIntervalMinutes)
                            put("heartbeat_max_interval_minutes", config.maxIntervalMinutes)
                            put("heartbeat_timeout_seconds", config.generationTimeoutSeconds)
                            put("heartbeat_tool_step_limit", config.maxToolSteps)
                            put("good_night_active", store.isGoodNightActive())
                            store.lastUserMessageAt().takeIf { it > 0 }?.let { put("last_user_message_at_ms", it) }
                            store.lastAssistantMessageAt().takeIf { it > 0 }?.let { put("last_assistant_message_at_ms", it) }
                            store.readRegularTriggerAt()?.let { put("regular_trigger_at_ms", it) }
                            store.readNextTriggerAt()?.let { put("next_trigger_at_ms", it) }
                            put("sentinel_enabled", config.sentinel.enabled)
                            put("sentinel_min_interval_minutes", config.sentinel.minIntervalMinutes)
                            put("sentinel_max_interval_minutes", config.sentinel.maxIntervalMinutes)
                            put("sentinel_vision_timeout_seconds", config.sentinel.visionTimeoutSeconds)
                            put("sentinel_generation_timeout_seconds", config.sentinel.generationTimeoutSeconds)
                            put("sentinel_blocked_app_count", config.sentinel.blockedPackages.size)
                            put("sentinel_active", state.active)
                            put("sentinel_round_count", state.consecutiveRounds)
                            put("sentinel_revision", state.revision)
                            put("sentinel_anchor_at_ms", state.anchorAtMillis)
                            put("ordinary_not_before_ms", state.ordinaryNotBeforeMillis)
                            state.pauseReason?.safeSnapshotCode()?.let { put("sentinel_pause_reason", it) }
                            put("run_phase", runStatus.phase.name)
                            put("run_reason", runStatus.reason.name)
                            runStatus.triggerSource?.safeSnapshotCode()?.let { put("run_source", it) }
                            runStatus.startedAtMillis?.let { put("run_started_at_ms", it) }
                            runStatus.updatedAtMillis?.let { put("run_updated_at_ms", it) }
                            runStatus.durationMillis?.let { put("run_duration_ms", it) }
                            put("heartbeat_consecutive_failures", heartbeat.consecutiveFailures)
                            heartbeat.lastSuccessfulRunAtMillis?.let { put("heartbeat_last_success_at_ms", it) }
                            heartbeat.lastFailureAtMillis?.let { put("heartbeat_last_failure_at_ms", it) }
                            heartbeat.lastFailureReason?.let { put("heartbeat_last_failure_reason", it.name) }
                            heartbeat.nextRetryAtMillis?.let { put("heartbeat_next_retry_at_ms", it) }
                            heartbeat.lastRunDurationMillis?.let { put("heartbeat_last_run_duration_ms", it) }
                            heartbeat.lastTriggerSource?.safeSnapshotCode()?.let { put("heartbeat_last_source", it) }
                            heartbeat.lastStateRecoveryAtMillis?.let { put("heartbeat_state_recovery_at_ms", it) }
                            heartbeat.lastStateRecoveryArea?.safeSnapshotCode()?.let { put("heartbeat_state_recovery_area", it) }
                            put("sentinel_phase", sentinel.phase.safeSnapshotCode().orEmpty())
                            put("sentinel_reason", sentinel.reason.safeSnapshotCode().orEmpty())
                            put("sentinel_updated_at_ms", sentinel.updatedAtMillis)
                            sentinel.triggerSource?.safeSnapshotCode()?.let { put("sentinel_source", it) }
                            sentinel.toolCalled?.let { put("sentinel_tool_called", it) }
                            sentinel.durationMillis?.let { put("sentinel_duration_ms", it) }
                            sentinel.lastCompletedDurationMillis?.let { put("sentinel_last_duration_ms", it) }
                            sentinel.lastSuccessfulAtMillis?.let { put("sentinel_last_success_at_ms", it) }
                            sentinel.lastFailureAtMillis?.let { put("sentinel_last_failure_at_ms", it) }
                            sentinel.lastFailureReason?.safeSnapshotCode()?.let { put("sentinel_last_failure_reason", it) }
                            put("sentinel_consecutive_failures", sentinel.consecutiveFailures)
                        })
                    } finally {
                        store.close()
                    }
                }
            })
        }
    }

    fun onApplicationCreated(application: Application) {
        polling = McpBackgroundPollingRunner(application)
        polling.observe(heartbeatScope)
        HeartbeatNotifications.createChannel(application)
        val store = HeartbeatConfigStore(application)
        val enabled = store.readAllConfigs().any { it.enabled }
        store.close()
        if (!enabled) HeartbeatForegroundService.stopPersistent(application)
        heartbeatScope.launch {
            // Only reconcile against a successful read. The UI flow can emit defaults on I/O failure.
            val settingsStore = GlobalContext.get().get<SettingsStore>()
            var previous: Set<String>? = null
            settingsStore.settingsFlow.collect { settings ->
                if (settings.init) return@collect
                val ids = settings.assistants.mapTo(mutableSetOf()) { it.id.toString() }
                if (ids == previous) return@collect
                val snapshot = runCatching { settingsStore.cleanupSnapshot() }.getOrNull() ?: return@collect
                if (snapshot.assistants.map { it.id.toString() }.toSet() != ids) return@collect
                previous = ids
                val configs = HeartbeatConfigStore(application)
                try {
                    val owners = configs.readAllConfigs().mapNotNull { it.assistantId }.toSet() +
                        HeartbeatScheduleStore(application).planOwners()
                    (owners - ids).forEach(configs::forgetAssistant)
                } finally {
                    configs.close()
                }
            }
        }
        SentinelReadiness.beginRebindGrace()
        SentinelReadiness.restorePendingNotice(application)
        heartbeatScope.launch {
            runCatching {
                cleanupLegacySentinelImages(application, GlobalContext.get().get<AppDatabase>())
            }.onFailure {
                Log.e("SentinelImageCleanup", "Legacy screenshot cleanup failed; it will retry later")
            }
            // Application can be created by a broadcast before Android allows a service start.
            HeartbeatScheduler.sync(application, recoverOverdue = false)
            SentinelReadiness.checkAllAssistantsAsync(application)
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : LifecycleEventObserver {
            override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) {
                if (event == Lifecycle.Event.ON_START) {
                    polling.retryKeepAlive()
                    SentinelReadiness.beginRebindGrace()
                    heartbeatScope.launch {
                        HeartbeatScheduler.sync(application)
                        SentinelReadiness.checkAllAssistantsAsync(application)
                    }
                }
            }
        })
    }

    fun onUserMessageSent(context: Context, message: UIMessage, assistantId: Uuid?) {
        HeartbeatUserActivity.record(context, message, assistantId?.toString())
    }

    fun onAssistantMessageSent(context: Context, message: UIMessage, assistantId: Uuid?) {
        HeartbeatUserActivity.recordAssistantMessage(context, message, assistantId?.toString())
    }

    fun additionalTools(context: Context, assistantId: Uuid?, conversationId: Uuid? = null): List<Tool> {
        if (assistantId == null) return emptyList()
        return listOf(HeartbeatScheduleTool(context, assistantId, conversationId).tool)
    }

    fun additionalConversationModeTools(context: Context, assistantId: Uuid?, conversationId: Uuid?): List<Tool> = emptyList()

    fun isConversationModeEnabled(context: Context, conversationId: Uuid): Boolean = false

    fun conversationMode(context: Context, conversationId: Uuid): LocalConversationMode? = null

    fun observeConversationMode(context: Context, conversationId: Uuid): Flow<Boolean> = flowOf(false)

    fun observeConversationModeKind(context: Context, conversationId: Uuid): Flow<LocalConversationMode?> = flowOf(null)

    fun buildConversationModeSelectionPrompt(selectedText: String): String? = null

    fun isConversationModeSelectionRequest(messages: List<UIMessage>): Boolean = false

    fun isConversationModeSelectionPrompt(message: UIMessage): Boolean = false

    fun isConversationModeSelectionMessage(message: UIMessage): Boolean = false

    fun isConversationModeSelectionResult(tool: UIMessagePart.Tool): Boolean = false

    fun conversationModeGenerationConfig(
        context: Context,
        settings: Settings,
        assistant: Assistant,
        conversationId: Uuid,
    ): LocalConversationModeGenerationConfig? = null

    suspend fun setConversationMode(
        context: Context,
        conversationId: Uuid,
        enabled: Boolean,
        settings: Settings,
        assistant: Assistant,
        messages: List<UIMessage>,
        startNodeId: Uuid?,
        mode: LocalConversationMode = LocalConversationMode.LISTENING,
    ) = Unit

    suspend fun setConversationModeKind(
        context: Context,
        conversationId: Uuid,
        mode: LocalConversationMode,
    ) = Unit

    fun getConversationModeStartNodeId(context: Context, conversationId: Uuid): Uuid? = null

    suspend fun buildConversationModePrompt(
        context: Context,
        assistantId: Uuid,
        conversationId: Uuid,
    ): String? = null

    fun buildConversationModeCompressionPrompt(context: Context): String? = null

    suspend fun extractConversationModeLearning(
        context: Context,
        settings: Settings,
        assistant: Assistant,
        conversationId: Uuid,
        messages: List<UIMessage>,
    ) = Unit

    fun isLocalToolGroupStep(tool: UIMessagePart.Tool): Boolean = false

    fun isLocalLearningStageTool(tool: UIMessagePart.Tool): Boolean = false

    fun isLocalCorrectionToolStep(tool: UIMessagePart.Tool): Boolean = false

    fun isHiddenLocalToolStep(tool: UIMessagePart.Tool): Boolean = false

    fun isMessageRenderedOutsideChat(message: UIMessage): Boolean = false

    @Composable
    fun renderLocalModelSettings(context: Context, settings: Settings) = Unit

    fun splitLocalAssistantText(parts: List<UIMessagePart>, text: String): List<String> = listOf(text)

    fun sanitizeLocalToolStageMessage(message: UIMessage): UIMessage = message

    fun localToolContinuationPrompt(tools: List<UIMessagePart.Tool>): String? = null

    @Composable
    fun renderConversationModeSelectionResult(
        tool: UIMessagePart.Tool?,
        onDismiss: () -> Unit,
    ) = Unit
}

private val SNAPSHOT_CODE_PATTERN = Regex("[A-Za-z0-9_.-]{1,64}")

private fun String.safeSnapshotCode(): String? = takeIf(SNAPSHOT_CODE_PATTERN::matches)

fun CardGroupScope.addLocalSettingsExtension(context: Context) {
    item(
        onClick = { context.startActivity(Intent(context, HeartbeatSettingsActivity::class.java)) },
        leadingContent = { Icon(HeartIcon, null) },
        supportingContent = { Text(stringResource(R.string.heartbeat_settings_description)) },
        headlineContent = { Text(stringResource(R.string.heartbeat_settings_title)) },
    )
}

@Composable
fun ChainOfThoughtScope.renderLocalToolStep(tool: UIMessagePart.Tool, loading: Boolean): Boolean = false

@Composable
fun LocalConversationModeButton(conversationId: Uuid, onToggle: () -> Unit) = Unit

@Composable
fun LocalConversationModeSelector(
    mode: LocalConversationMode,
    onSelect: (LocalConversationMode) -> Unit,
) = Unit

@Composable
fun LocalEnglishReviewButton() = Unit

@Composable
fun LocalConversationModeLabel(conversationId: Uuid) = Unit
