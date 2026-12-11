package me.rerere.rikkahub.personal.heartbeat

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.common.android.Logging
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppStartupNotice
import me.rerere.rikkahub.data.event.AppStartupNoticeRegistry
import me.rerere.rikkahub.data.model.Assistant
import org.koin.core.context.GlobalContext

data class SentinelReadinessCheck(
    val accessibility: SentinelAccessibilityState,
    val visionReady: Boolean,
) {
    val accessibilityReady: Boolean get() = accessibility == SentinelAccessibilityState.CONNECTED
    val shouldAutoDisable: Boolean get() = accessibility == SentinelAccessibilityState.DISABLED
    val allReady: Boolean get() = accessibilityReady && visionReady
    val missingAccessibility: Boolean get() = !accessibilityReady
    val missingVision: Boolean get() = !visionReady

    val reasonCode: String
        get() = when {
            missingAccessibility && missingVision -> REASON_BOTH_UNAVAILABLE
            missingAccessibility -> REASON_ACCESSIBILITY_DISCONNECTED
            missingVision -> REASON_VISION_REQUIRED
            else -> ""
        }

    companion object {
        const val REASON_BOTH_UNAVAILABLE = "accessibility_and_vision_unavailable"
        const val REASON_ACCESSIBILITY_DISCONNECTED = "accessibility_disconnected"
        const val REASON_VISION_REQUIRED = "vision_configuration_required"
    }
}

data class SentinelWakeGateResult(
    val ready: Boolean,
    val config: HeartbeatConfig,
    val check: SentinelReadinessCheck,
)

@Serializable
internal data class SentinelDisabledNoticeRecord(
    val assistantId: String,
    val assistantName: String,
    val missingAccessibility: Boolean,
    val missingVision: Boolean,
    val createdAtMillis: Long,
)

internal fun upsertSentinelDisabledNotice(
    records: List<SentinelDisabledNoticeRecord>,
    record: SentinelDisabledNoticeRecord,
): List<SentinelDisabledNoticeRecord> = records.filterNot { it.assistantId == record.assistantId } + record

internal fun removeSentinelDisabledNotice(
    records: List<SentinelDisabledNoticeRecord>,
    assistantId: String,
): List<SentinelDisabledNoticeRecord> = records.filterNot { it.assistantId == assistantId }

internal fun canRunSentinelReadiness(settings: Settings): Boolean = !settings.init

enum class SentinelAccessibilityState { CONNECTED, UNBOUND, DISABLED }

internal data class SentinelAccessibilitySignals(
    val serviceReady: Boolean,
    val enabledByManager: Boolean,
    val settingsSecureFound: Boolean,
    val settingsSecureReadable: Boolean,
    val settingsAccessibilityEnabled: Boolean? = null,
) {
    fun state(inRebindGrace: Boolean): SentinelAccessibilityState = when {
        serviceReady -> SentinelAccessibilityState.CONNECTED
        inRebindGrace -> SentinelAccessibilityState.UNBOUND
        settingsAccessibilityEnabled == false -> SentinelAccessibilityState.DISABLED
        // An empty manager list can also mean that Android has yet to bind the service.
        enabledByManager || !settingsSecureReadable || settingsSecureFound ->
            SentinelAccessibilityState.UNBOUND
        else -> SentinelAccessibilityState.DISABLED
    }
}

internal fun readSentinelAccessibilitySignals(
    serviceReady: Boolean,
    enabledByManager: Boolean,
    readServices: () -> String?,
    readAccessibilityEnabled: () -> Int,
    matchesService: (String) -> Boolean,
): SentinelAccessibilitySignals {
    val secure = runCatching {
        val services = readServices()
        val enabled = readAccessibilityEnabled() != 0
        enabled to (enabled && !services.isNullOrBlank() && services.split(':').any(matchesService))
    }
    return SentinelAccessibilitySignals(
        serviceReady = serviceReady,
        enabledByManager = enabledByManager,
        settingsSecureFound = secure.getOrNull()?.second == true,
        settingsSecureReadable = secure.isSuccess,
        settingsAccessibilityEnabled = secure.getOrNull()?.first,
    )
}

/**
 * Evaluates Sentinel prerequisites (Accessibility capture + Vision model) without blocking app startup,
 * gates heartbeat wakes to fall back to ordinary heartbeats when incomplete, and preserves Sentinel
 * user intent while accessibility is unavailable.
 */
object SentinelReadiness {
    private const val TAG = "Sentinel"
    private const val NOTICE_PREFS_NAME = "personal_heartbeat_sentinel_notice"
    private const val NOTICE_KEY = "pending_disabled_notice"
    private const val NOTICE_ID_PREFIX = "sentinel_auto_disabled:"
    private val enforceLock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private const val REBIND_GRACE_MILLIS = 8_000L
    @Volatile private var rebindGraceUntil = 0L

    fun beginRebindGrace() = synchronized(enforceLock) {
        rebindGraceUntil = SystemClock.elapsedRealtime() + REBIND_GRACE_MILLIS
    }

    internal fun buildAutoDisabledConfig(config: HeartbeatConfig): HeartbeatConfig =
        config.copy(sentinel = config.sentinel.copy(enabled = false)).normalized()

    private fun readAccessibility(context: Context): SentinelAccessibilitySignals {
        val expectedPackage = context.packageName
        val expectedClass = SentinelCaptureService::class.java.name
        val enabledByManager = runCatching {
            context.getSystemService(AccessibilityManager::class.java)
                ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.any { info ->
                    val service = info.resolveInfo?.serviceInfo
                    service?.packageName == expectedPackage && service.name == expectedClass
                } == true
        }.getOrDefault(false)

        val target = ComponentName(context, SentinelCaptureService::class.java)
        val resolver = context.contentResolver
        return readSentinelAccessibilitySignals(
            serviceReady = SentinelCaptureService.ready(),
            enabledByManager = enabledByManager,
            readServices = {
                AndroidSettings.Secure.getString(resolver, AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            },
            readAccessibilityEnabled = {
                AndroidSettings.Secure.getInt(resolver, AndroidSettings.Secure.ACCESSIBILITY_ENABLED, 0)
            },
            matchesService = { ComponentName.unflattenFromString(it) == target },
        )
    }

    private fun accessibilityState(context: Context): SentinelAccessibilityState {
        val signals = readAccessibility(context)
        val state = signals.state(inRebindGrace = SystemClock.elapsedRealtime() < rebindGraceUntil)
        val secureFound = signals.settingsSecureFound
        val secureReadable = signals.settingsSecureReadable
        Log.i(
            TAG,
            "accessibility=$state serviceReady=${signals.serviceReady} enabledByManager=${signals.enabledByManager} " +
                "settingsSecureFound=$secureFound settingsSecureReadable=$secureReadable",
        )
        DiagnosticLogStore.record(
            DiagnosticEventKind.SENTINEL_ACCESSIBILITY,
            mapOf(
                DiagnosticField.STATE to DiagnosticValue.EnumValue(state.name.lowercase()),
                DiagnosticField.SERVICE_READY to DiagnosticValue.BooleanValue(signals.serviceReady),
                DiagnosticField.ENABLED_BY_MANAGER to DiagnosticValue.BooleanValue(signals.enabledByManager),
                DiagnosticField.SETTINGS_SECURE_FOUND to DiagnosticValue.BooleanValue(secureFound),
                DiagnosticField.SETTINGS_SECURE_READABLE to DiagnosticValue.BooleanValue(secureReadable),
            ),
        )
        return state
    }

    fun check(
        context: Context,
        settings: Settings,
        assistant: Assistant,
        config: HeartbeatConfig,
    ): SentinelReadinessCheck {
        val accessibility = accessibilityState(context)
        val selection = SentinelVision.configured(settings, assistant)
        val visionReady = SentinelVision.ready(selection, config.sentinel)
        return SentinelReadinessCheck(
            accessibility = accessibility,
            visionReady = visionReady,
        )
    }

    /**
     * Runs before a scheduled or manual heartbeat wake creates Sentinel tools/prompts.
     * Incomplete prerequisites fall back to an ordinary heartbeat for this run. A confirmed
     * accessibility shutdown pauses observation without overwriting the user's switch.
     */
    fun enforceBeforeWake(
        context: Context,
        settings: Settings,
        assistant: Assistant,
        config: HeartbeatConfig,
        mutateStore: Boolean,
    ): SentinelWakeGateResult {
        val result = check(context, settings, assistant, config)
        if (!config.enabled || !config.sentinel.enabled || result.allReady) {
            return SentinelWakeGateResult(ready = config.enabled && config.sentinel.enabled && result.allReady, config = config, check = result)
        }
        if (mutateStore && result.shouldAutoDisable) {
            applyAccessibilityPaused(
                context = context.applicationContext,
                assistant = assistant,
                fallbackConfig = config,
                check = result,
                rescheduleOnPause = false,
            )
        }
        val effective = buildAutoDisabledConfig(config)
        return SentinelWakeGateResult(ready = false, config = effective, check = result)
    }

    suspend fun checkAllAssistantsAsync(context: Context) {
        val appContext = context.applicationContext
        val settingsStore = runCatching { GlobalContext.get().get<SettingsStore>() }.getOrNull() ?: return
        while (true) {
            val remaining = rebindGraceUntil - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            delay(remaining)
        }
        val settings = runCatching { settingsStore.settingsFlowRaw.first() }.getOrNull() ?: return
        checkAllAssistants(appContext, settings)
    }

    private fun checkAllAssistants(context: Context, settings: Settings) {
        if (!canRunSentinelReadiness(settings)) return
        val appContext = context.applicationContext
        val rootStore = HeartbeatConfigStore(appContext)
        val configs = try {
            rootStore.readAllConfigs().filter { it.enabled && it.sentinel.enabled && !it.assistantId.isNullOrBlank() }
        } finally {
            rootStore.close()
        }
        if (configs.isEmpty()) return

        val assistantsById = settings.assistants.associateBy { it.id.toString() }
        val accessibility = accessibilityState(appContext)
        if (accessibility != SentinelAccessibilityState.DISABLED) return
        configs.forEach { config ->
            val assistant = assistantsById[config.assistantId] ?: return@forEach
            val selection = SentinelVision.configured(settings, assistant)
            applyAccessibilityPaused(
                context = appContext,
                assistant = assistant,
                fallbackConfig = config,
                check = SentinelReadinessCheck(accessibility, SentinelVision.ready(selection, config.sentinel)),
                rescheduleOnPause = true,
            )
        }
    }

    fun onAccessibilityConnected(context: Context) = synchronized(enforceLock) {
        if (!SentinelCaptureService.ready()) return@synchronized
        val appContext = context.applicationContext
        val rootStore = HeartbeatConfigStore(appContext)
        val configs = try {
            rootStore.readAllConfigs()
        } finally {
            rootStore.close()
        }
        configs.filter { it.enabled && it.sentinel.enabled }.forEach { config ->
            val assistantId = config.assistantId?.takeIf { it.isNotBlank() } ?: return@forEach
            val store = HeartbeatConfigStore(appContext, assistantId)
            try {
                if (!SentinelCaptureService.ready()) return@synchronized
                val latest = store.read()
                if (!latest.enabled || !latest.sentinel.enabled) return@forEach
                val pauseReason = store.readSentinelState().pauseReason
                if (pauseReason != SentinelReadinessCheck.REASON_ACCESSIBILITY_DISCONNECTED &&
                    pauseReason != SentinelReadinessCheck.REASON_BOTH_UNAVAILABLE
                ) return@forEach
                var recovered = false
                store.updateSentinelState { state ->
                    when (state.pauseReason) {
                        SentinelReadinessCheck.REASON_ACCESSIBILITY_DISCONNECTED -> {
                            recovered = true
                            state.copy(pauseReason = null).invalidate()
                        }
                        SentinelReadinessCheck.REASON_BOTH_UNAVAILABLE -> {
                            recovered = true
                            state.copy(pauseReason = SentinelReadinessCheck.REASON_VISION_REQUIRED).invalidate()
                        }
                        else -> state
                    }
                }
                if (recovered) clearPendingNotice(appContext, assistantId)
            } finally {
                store.close()
            }
        }
    }

    fun restorePendingNotice(context: Context) {
        val appContext = context.applicationContext
        val record = readPendingNotices(appContext).lastOrNull() ?: return
        publishNotice(appContext, record)
    }

    fun clearPendingNotice(context: Context, assistantId: String) {
        val appContext = context.applicationContext
        synchronized(enforceLock) {
            val current = readPendingNotices(appContext)
            val remaining = removeSentinelDisabledNotice(current, assistantId)
            if (remaining.size != current.size) {
                persistNotices(appContext, remaining)
                AppStartupNoticeRegistry.clear("$NOTICE_ID_PREFIX$assistantId")
                val next = remaining.lastOrNull()
                if (next == null) {
                    HeartbeatNotifications.cancelSentinelDisabled(appContext)
                } else {
                    publishNotice(appContext, next)
                    val (title, message) = formatNoticeText(appContext, next)
                    HeartbeatNotifications.showSentinelDisabled(appContext, next.assistantId, title, message)
                }
            }
        }
    }

    private fun applyAccessibilityPaused(
        context: Context,
        assistant: Assistant,
        fallbackConfig: HeartbeatConfig,
        check: SentinelReadinessCheck,
        rescheduleOnPause: Boolean,
    ): HeartbeatConfig = synchronized(enforceLock) {
        val assistantId = assistant.id.toString()
        val store = HeartbeatConfigStore(context, assistantId)
        try {
            val latest = store.read().let {
                if (it.assistantId.isNullOrBlank()) fallbackConfig else it
            }
            if (!latest.enabled || !latest.sentinel.enabled) return latest
            // The system may have rebound while another assistant was being checked.
            if (accessibilityState(context) != SentinelAccessibilityState.DISABLED) return latest
            val now = System.currentTimeMillis()
            store.updateSentinelState { it.exit(now, check.reasonCode).invalidate() }
            store.updateSentinelDiagnostics { it.complete("unavailable", check.reasonCode, now, false) }
            if (rescheduleOnPause && latest.enabled) {
                HeartbeatScheduler.scheduleNext(context, latest, preserveRegularPlan = true)
            }

            val assistantName = assistant.name.ifBlank { context.getString(R.string.app_name) }
            val notice = SentinelDisabledNoticeRecord(
                assistantId = assistantId,
                assistantName = assistantName,
                missingAccessibility = check.missingAccessibility,
                missingVision = check.missingVision,
                createdAtMillis = now,
            )
            val existing = readPendingNotices(context).any {
                it.assistantId == assistantId && it.missingAccessibility == notice.missingAccessibility &&
                    it.missingVision == notice.missingVision
            }
            if (existing) return latest
            persistNotice(context, notice)
            publishNotice(context, notice)
            val (_, message) = formatNoticeText(context, notice)
            HeartbeatNotifications.showSentinelDisabled(
                context = context,
                assistantId = assistantId,
                title = context.getString(R.string.sentinel_auto_disabled_title),
                content = message,
            )
            Logging.log("Heartbeat", "sentinel=accessibility_paused assistant=$assistantId reason=${check.reasonCode}")
            Log.w(TAG, "paused assistant=$assistantId reason=${check.reasonCode}")
            latest
        } finally {
            store.close()
        }
    }

    internal fun formatNoticeText(
        context: Context,
        record: SentinelDisabledNoticeRecord,
    ): Pair<String, String> {
        val title = context.getString(R.string.sentinel_auto_disabled_title)
        val message = when {
            record.missingAccessibility && record.missingVision ->
                context.getString(R.string.sentinel_auto_disabled_both, record.assistantName)
            record.missingAccessibility ->
                context.getString(R.string.sentinel_auto_disabled_accessibility, record.assistantName)
            else ->
                context.getString(R.string.sentinel_auto_disabled_vision, record.assistantName)
        }
        return title to message
    }

    private fun publishNotice(context: Context, record: SentinelDisabledNoticeRecord) {
        val appContext = context.applicationContext
        val (title, message) = formatNoticeText(appContext, record)
        val noticeId = "$NOTICE_ID_PREFIX${record.assistantId}"
        AppStartupNoticeRegistry.show(
            AppStartupNotice(
                id = noticeId,
                title = title,
                message = message,
                actionLabel = appContext.getString(R.string.sentinel_auto_disabled_action),
                dismissLabel = appContext.getString(R.string.sentinel_auto_disabled_dismiss),
                onAction = {
                    clearPendingNotice(appContext, record.assistantId)
                    appContext.startActivity(
                        Intent(appContext, HeartbeatSettingsActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            putExtra(HeartbeatSettingsActivity.EXTRA_ASSISTANT_ID, record.assistantId)
                        },
                    )
                },
                onDismiss = {
                    clearPendingNotice(appContext, record.assistantId)
                },
            ),
        )
    }

    private fun persistNotice(context: Context, record: SentinelDisabledNoticeRecord) {
        persistNotices(context, upsertSentinelDisabledNotice(readPendingNotices(context), record))
    }

    private fun persistNotices(context: Context, records: List<SentinelDisabledNoticeRecord>) {
        val preferences = context.getSharedPreferences(NOTICE_PREFS_NAME, Context.MODE_PRIVATE)
        if (records.isEmpty()) {
            preferences.edit().remove(NOTICE_KEY).apply()
        } else {
            preferences.edit()
                .putString(
                    NOTICE_KEY,
                    json.encodeToString(ListSerializer(SentinelDisabledNoticeRecord.serializer()), records),
                )
                .apply()
        }
    }

    private fun readPendingNotices(context: Context): List<SentinelDisabledNoticeRecord> {
        val raw = context.getSharedPreferences(NOTICE_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(NOTICE_KEY, null) ?: return emptyList()
        runCatching {
            json.decodeFromString(ListSerializer(SentinelDisabledNoticeRecord.serializer()), raw)
        }.getOrNull()?.let { return it }
        return runCatching { listOf(json.decodeFromString<SentinelDisabledNoticeRecord>(raw)) }
            .getOrDefault(emptyList())
    }
}
