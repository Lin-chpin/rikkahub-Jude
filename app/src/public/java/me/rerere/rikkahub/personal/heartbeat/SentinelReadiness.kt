package me.rerere.rikkahub.personal.heartbeat

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.text.TextUtils
import android.util.Log
import android.view.accessibility.AccessibilityManager
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import me.rerere.common.android.Logging
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppStartupNotice
import me.rerere.rikkahub.data.event.AppStartupNoticeRegistry
import me.rerere.rikkahub.data.model.Assistant
import org.koin.core.context.GlobalContext

data class SentinelReadinessCheck(
    val accessibilityReady: Boolean,
    val visionReady: Boolean,
) {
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

/**
 * Evaluates Sentinel prerequisites (Accessibility capture + Vision model) without blocking app startup,
 * gates heartbeat wakes to fall back to ordinary heartbeats when incomplete, and preserves Sentinel
 * parameters when auto-disabling the switch.
 */
object SentinelReadiness {
    private const val TAG = "Sentinel"
    private const val NOTICE_PREFS_NAME = "personal_heartbeat_sentinel_notice"
    private const val NOTICE_KEY = "pending_disabled_notice"
    private const val NOTICE_ID_PREFIX = "sentinel_auto_disabled:"
    private val enforceLock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    internal fun evaluatePrerequisites(
        accessibilityReady: Boolean,
        visionReady: Boolean,
    ): SentinelReadinessCheck = SentinelReadinessCheck(
        accessibilityReady = accessibilityReady,
        visionReady = visionReady,
    )

    internal fun buildAutoDisabledConfig(config: HeartbeatConfig): HeartbeatConfig =
        config.copy(sentinel = config.sentinel.copy(enabled = false)).normalized()

    fun isAccessibilityReady(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        if (SentinelCaptureService.ready()) return true
        return isAccessibilityServiceEnabledInSystem(context)
    }

    internal fun isAccessibilityServiceEnabledInSystem(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val expectedPackage = context.packageName
        val expectedClass = SentinelCaptureService::class.java.name
        val am = runCatching { context.getSystemService(AccessibilityManager::class.java) }.getOrNull()
        val enabledByManager = runCatching {
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.any { info ->
                    val si = info.resolveInfo?.serviceInfo
                    si?.packageName == expectedPackage && si.name == expectedClass
                } == true
        }.getOrDefault(false)
        if (enabledByManager) return true

        val accessibilityEnabled = runCatching {
            AndroidSettings.Secure.getInt(
                context.contentResolver,
                AndroidSettings.Secure.ACCESSIBILITY_ENABLED,
                0,
            ) == 1
        }.getOrDefault(false)
        if (!accessibilityEnabled) return false

        val enabledServices = runCatching {
            AndroidSettings.Secure.getString(
                context.contentResolver,
                AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
        }.getOrDefault("")
        if (enabledServices.isBlank()) return false

        val target = ComponentName(context, SentinelCaptureService::class.java)
        val splitter = TextUtils.SimpleStringSplitter(':').apply { setString(enabledServices) }
        while (splitter.hasNext()) {
            if (ComponentName.unflattenFromString(splitter.next()) == target) return true
        }
        return false
    }

    fun check(
        context: Context,
        settings: Settings,
        assistant: Assistant,
        config: HeartbeatConfig,
    ): SentinelReadinessCheck {
        val accessibilityReady = isAccessibilityReady(context)
        val selection = SentinelVision.configured(settings, assistant)
        val visionReady = SentinelVision.ready(selection, config.sentinel)
        return evaluatePrerequisites(
            accessibilityReady = accessibilityReady,
            visionReady = visionReady,
        )
    }

    /**
     * Runs before a scheduled or manual heartbeat wake creates Sentinel tools/prompts.
     * If Sentinel is enabled but prerequisites are incomplete, auto-disables Sentinel (preserving
     * parameters) and lets this run proceed cleanly as an ordinary heartbeat.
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
        val disabled = if (mutateStore) {
            applyAutoDisable(
                context = context.applicationContext,
                assistant = assistant,
                fallbackConfig = config,
                check = result,
                rescheduleOnDisable = false,
            )
        } else {
            buildAutoDisabledConfig(config)
        }
        return SentinelWakeGateResult(ready = false, config = disabled, check = result)
    }

    suspend fun checkAllAssistantsAsync(context: Context) {
        val appContext = context.applicationContext
        val settingsStore = runCatching { GlobalContext.get().get<SettingsStore>() }.getOrNull() ?: return
        val settings = runCatching { settingsStore.settingsFlowRaw.first() }.getOrNull() ?: return
        checkAllAssistants(appContext, settings)
    }

    fun checkAllAssistants(context: Context, settings: Settings) {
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
        configs.forEach { config ->
            val assistant = assistantsById[config.assistantId] ?: return@forEach
            val result = check(appContext, settings, assistant, config)
            if (!result.allReady) {
                applyAutoDisable(
                    context = appContext,
                    assistant = assistant,
                    fallbackConfig = config,
                    check = result,
                    rescheduleOnDisable = true,
                )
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

    private fun applyAutoDisable(
        context: Context,
        assistant: Assistant,
        fallbackConfig: HeartbeatConfig,
        check: SentinelReadinessCheck,
        rescheduleOnDisable: Boolean,
    ): HeartbeatConfig = synchronized(enforceLock) {
        val assistantId = assistant.id.toString()
        val store = HeartbeatConfigStore(context, assistantId)
        try {
            val latest = store.read().let {
                if (it.assistantId.isNullOrBlank()) fallbackConfig else it
            }
            if (!latest.enabled || !latest.sentinel.enabled) {
                return latest
            }
            val now = System.currentTimeMillis()
            val disabled = buildAutoDisabledConfig(latest)
            store.update(disabled)
            store.updateSentinelState { it.exit(now, check.reasonCode).invalidate() }
            store.updateSentinelDiagnostics { it.complete("unavailable", check.reasonCode, now, false) }
            if (rescheduleOnDisable && disabled.enabled) {
                HeartbeatScheduler.scheduleNext(context, disabled, preserveRegularPlan = true)
            }

            val assistantName = assistant.name.ifBlank { context.getString(R.string.app_name) }
            val notice = SentinelDisabledNoticeRecord(
                assistantId = assistantId,
                assistantName = assistantName,
                missingAccessibility = check.missingAccessibility,
                missingVision = check.missingVision,
                createdAtMillis = now,
            )
            persistNotice(context, notice)
            publishNotice(context, notice)
            val (_, message) = formatNoticeText(context, notice)
            HeartbeatNotifications.showSentinelDisabled(
                context = context,
                assistantId = assistantId,
                title = context.getString(R.string.sentinel_auto_disabled_title),
                content = message,
            )
            Logging.log("Heartbeat", "sentinel=auto_disabled assistant=$assistantId reason=${check.reasonCode}")
            Log.w(TAG, "auto-disabled assistant=$assistantId reason=${check.reasonCode}")
            disabled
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
