package me.rerere.rikkahub.personal.heartbeat

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import me.rerere.common.android.Logging
import me.rerere.rikkahub.service.VoiceCallSessionRegistry

object HeartbeatScheduler {
    private const val REQUEST_CODE = 47021
    private const val LOG_TAG = "Heartbeat"
    @Synchronized
    internal fun planChanged(context: Context, assistantId: String?) {
        if (assistantId == null) return
        val store = HeartbeatConfigStore(context, assistantId)
        val config = try { store.read() } finally { store.close() }
        if (config.enabled) scheduleNext(context, config, preserveRegularPlan = true)
    }

    @Synchronized
    internal fun timeZoneChanged(context: Context) {
        val now = System.currentTimeMillis()
        HeartbeatScheduleStore(context).planOwners().forEach { id ->
            if (HeartbeatScheduleStore(context, id).refreshCalendar(now)) planChanged(context, id)
        }
    }

    private const val MIN_SCHEDULE_LEAD_MILLIS = 1_000L

    /** Keeps one AlarmManager alarm armed for the earliest enabled assistant. */
    @Synchronized
    fun sync(context: Context, recoverOverdue: Boolean = true) {
        val now = System.currentTimeMillis()
        val plans = readAlarmPlans(context, now)
        if (plans.isEmpty()) {
            cancel(context)
            return
        }
        if (recoverOverdue) recoverOverdueHeartbeats(plans, now) { config, triggerAt ->
            dispatchOverdue(context, config, triggerAt, now, "sync_overdue")
        }
        plans.forEach { (config, triggerAt) ->
            if (triggerAt != null && triggerAt <= now) return@forEach
            val autonomousWakeAt = HeartbeatScheduleStore(context)
                .nextWakeAtMillis(config.assistantId!!)
            val autonomousTriggerEarlier = autonomousWakeAt != null && autonomousWakeAt > now &&
                triggerAt?.let { autonomousWakeAt < it } == true
            // Reopening the app must not postpone an already scheduled heartbeat.
            if (triggerAt == null || autonomousTriggerEarlier) {
                scheduleNext(context, config, preserveRegularPlan = triggerAt != null)
            }
        }
        rearmEarliest(context)
    }

    @Synchronized
    fun scheduleNext(
        context: Context,
        rawConfig: HeartbeatConfig,
        intervalAnchorAtMillis: Long? = null,
        preserveRegularPlan: Boolean = false,
        deferOverdueAutonomousWake: Boolean = false,
        autonomousRun: Boolean = false,
    ) {
        val normalized = rawConfig.normalized()
        val cycleStore = HeartbeatConfigStore(context, normalized.assistantId)
        val cycle = cycleStore.readSentinelState()
        cycleStore.close()
        val config = normalized.forCurrentCycle(cycle)
        val assistantId = config.assistantId
        if (!config.enabled || assistantId.isNullOrBlank()) {
            cancel(context, assistantId)
            return
        }

        val store = HeartbeatConfigStore(context, assistantId)
        val goodNightActive = store.isGoodNightActive()
        val lastAssistantMessageAt = store.lastAssistantMessageAt()
        val lastUserMessageAt = store.lastUserMessageAt()
        val existingRegularTriggerAt = store.readRegularTriggerAt()
        val now = System.currentTimeMillis()
        val desireState = store.readDesireState().advance(now)
        val retryAtMillis = store.readDiagnostics().nextRetryAtMillis
        store.recordDesireState(desireState)
        store.close()
        val autonomousWakeAt = HeartbeatScheduleStore(context)
            .nextWakeAtMillis(assistantId)
        val delayMinutes = config.nightIntervalMinutes(cycle, goodNightActive)?.toLong() ?: run {
            val baseDelayMinutes = desireState.nextWakeMinutes(
                minimum = config.minIntervalMinutes,
                maximum = config.maxIntervalMinutes,
            )
            HeartbeatScheduleTiming.jitteredDelayMinutes(
                baseMinutes = baseDelayMinutes,
                minimumMinutes = config.minIntervalMinutes,
                maximumMinutes = config.maxIntervalMinutes,
            )
        }
        val preserveUserPlan = intervalAnchorAtMillis != null && lastUserMessageAt > intervalAnchorAtMillis
        val regularTriggerAt = retainedRegularTrigger(
            existingRegularTriggerAt, now, preserveRegularPlan || preserveUserPlan, autonomousRun,
        )
            ?: HeartbeatScheduleTiming.nextRegularTriggerAtMillis(
            nowMillis = now,
            delayMinutes = delayMinutes,
            anchorAtMillis = if (intervalAnchorAtMillis != null) {
                maxOf(intervalAnchorAtMillis, lastUserMessageAt, cycle.anchorAtMillis)
            } else {
                maxOf(lastAssistantMessageAt, lastUserMessageAt, cycle.anchorAtMillis).takeIf { it > 0L }
            },
            preserveAnchor = intervalAnchorAtMillis != null,
            minimumLeadMillis = MIN_SCHEDULE_LEAD_MILLIS,
        )
        HeartbeatConfigStore(context, assistantId).run { recordRegularTriggerAt(regularTriggerAt); close() }
        if (!cycle.active && cycle.anchorAtMillis > 0) {
            HeartbeatConfigStore(context, assistantId).run {
                updateSentinelState { it.copy(ordinaryNotBeforeMillis = regularTriggerAt) }
                close()
            }
        }
        val retryAwareTriggerAt = if (cycle.active) regularTriggerAt else
            HeartbeatScheduleTiming.earliestRetryOrRegularTriggerAtMillis(
                nowMillis = now,
                retryAtMillis = retryAtMillis,
                regularTriggerAtMillis = regularTriggerAt,
            )
        val autonomousTriggerAt = autonomousWakeAt?.let {
            autonomousTriggerTime(it, now, deferOverdueAutonomousWake || VoiceCallSessionRegistry.isActive(), retryAtMillis)
        }
        val triggerAt = listOfNotNull(retryAwareTriggerAt, autonomousTriggerAt).minOrNull()
            ?: retryAwareTriggerAt
        scheduleAt(context, triggerAt, assistantId)
    }

    @Synchronized
    fun cancel(context: Context, assistantId: String? = null) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val existing = alarmPendingIntent(context, PendingIntent.FLAG_NO_CREATE)
        if (existing != null && assistantId == null) alarmManager.cancel(existing)

        if (assistantId == null) {
            val rootStore = HeartbeatConfigStore(context)
            rootStore.readAllConfigs().forEach { config ->
                HeartbeatConfigStore(context, config.assistantId).run {
                    recordNextTriggerAt(null)
                    clearPendingRetry()
                    close()
                }
            }
            rootStore.close()
        } else {
            HeartbeatConfigStore(context, assistantId).run {
                recordNextTriggerAt(null)
                clearPendingRetry()
                close()
            }
            rearmEarliest(context)
        }
        val remaining = HeartbeatConfigStore(context)
        val anyEnabled = try { remaining.readAllConfigs().any { it.enabled } } finally { remaining.close() }
        if (!anyEnabled) HeartbeatForegroundService.stopPersistent(context)
        Logging.log(LOG_TAG, "schedule=cancelled assistant=$assistantId")
    }

    fun triggerNow(context: Context, assistantId: String?) {
        startHeartbeatService(context, true, "manual", false, assistantId)
    }

    fun triggerReadOnlyTest(context: Context, assistantId: String?, draft: HeartbeatConfig? = null) {
        startHeartbeatService(context, true, "read_only_test", true, assistantId, draft = draft)
    }

    @Synchronized
    fun onAlarmReceived(context: Context, intent: Intent?) {
        val assistantId = intent?.getStringExtra(HeartbeatForegroundService.EXTRA_ASSISTANT_ID)
        val now = System.currentTimeMillis()
        recoverOverdueHeartbeats(readAlarmPlans(context, now), now) { config, triggerAt ->
            (assistantId == null || config.assistantId == assistantId) &&
                dispatchOverdue(context, config, triggerAt, now, "alarm")
        }
        rearmEarliest(context)
    }

    private fun dispatchOverdue(
        context: Context,
        config: HeartbeatConfig,
        triggerAt: Long,
        now: Long,
        source: String,
    ): Boolean {
        val store = HeartbeatConfigStore(context, config.assistantId)
        val status = store.readRunStatus()
        val runTimeoutMillis = config.forCurrentCycle(store.readSentinelState()).generationTimeoutSeconds * 1_000L
        store.close()
        return recoverOverdueHeartbeat(
            triggerAt = triggerAt,
            now = now,
            status = status,
            runTimeoutMillis = runTimeoutMillis,
            isVoiceCallActive = VoiceCallSessionRegistry::isActive,
            onVoiceCallBlocked = {
                skipForVoiceCall(context, config, source, readOnlyTest = false)
            },
            dispatch = {
                startHeartbeatService(context, false, source, false, config.assistantId, triggerAt)
            },
        )
    }

    fun skipForVoiceCall(context: Context, config: HeartbeatConfig, source: String, readOnlyTest: Boolean) {
        val store = HeartbeatConfigStore(context, config.assistantId)
        store.recordRunStatus(
            phase = HeartbeatRunPhase.SKIPPED_BUSY,
            reason = HeartbeatRunReason.VOICE_CALL_ACTIVE,
            triggerSource = source,
            completionImpact = if (readOnlyTest) HeartbeatRunImpact.NEUTRAL else HeartbeatRunImpact.SKIPPED,
        )
        store.close()
        if (!readOnlyTest && config.enabled) {
            scheduleNext(context, config, preserveRegularPlan = true, deferOverdueAutonomousWake = true)
        }
    }

    @Synchronized
    fun consumePendingTrigger(context: Context, assistantId: String?, expectedTriggerAt: Long?): Boolean {
        if (assistantId == null) return expectedTriggerAt == null
        val store = HeartbeatConfigStore(context, assistantId)
        val matches = expectedTriggerAt == null ||
            (store.readNextTriggerAt() == expectedTriggerAt && expectedTriggerAt <= System.currentTimeMillis())
        if (matches) {
            // Keep a real alarm until normal completion replaces it, even with just one assistant.
            val config = store.read().forCurrentCycle(store.readSentinelState())
            store.recordNextTriggerAt(recoveryTriggerAt(System.currentTimeMillis(), config))
        }
        store.close()
        rearmEarliest(context)
        return matches
    }

    private fun scheduleAt(context: Context, triggerAt: Long, assistantId: String) {
        val store = HeartbeatConfigStore(context, assistantId)
        val previousTriggerAt = store.readNextTriggerAt()
        store.recordNextTriggerAt(triggerAt)
        store.close()
        rearmEarliest(context)
        if (previousTriggerAt != triggerAt) {
            Logging.log(LOG_TAG, "schedule=armed assistant=$assistantId triggerAt=$triggerAt")
        }
    }

    private fun readAlarmPlans(context: Context, now: Long): List<HeartbeatAlarmPlan> {
        val rootStore = HeartbeatConfigStore(context)
        val plans = rootStore.readAllConfigs()
            .filter { it.enabled && !it.assistantId.isNullOrBlank() }
            .map { config ->
                HeartbeatConfigStore(context, config.assistantId).run {
                    val timeout = config.forCurrentCycle(readSentinelState()).generationTimeoutSeconds * 1_000L
                    HeartbeatAlarmPlan(config, readNextTriggerAt(), readRunStatus().activeUntil(now, timeout))
                        .also { close() }
                }
            }
        rootStore.close()
        return plans
    }

    @Synchronized
    internal fun rearmEarliest(context: Context) {
        val now = System.currentTimeMillis()
        val plans = readAlarmPlans(context, now)
        val earliest = nextHeartbeatAlarm(plans, now, MIN_SCHEDULE_LEAD_MILLIS)

        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val existing = alarmPendingIntent(context, PendingIntent.FLAG_NO_CREATE)
        if (earliest == null) {
            if (existing != null) alarmManager.cancel(existing)
            return
        }
        val (config, triggerAt) = earliest
        val assistantId = requireNotNull(config.assistantId)
        val pendingIntent = requireNotNull(alarmPendingIntent(context, PendingIntent.FLAG_UPDATE_CURRENT, assistantId))
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
        val mode = armHeartbeatAlarm(
            useAlarmClock = config.useAlarmClock,
            canScheduleExactAlarms = exact,
            setAlarmClock = {
                val showIntent = PendingIntent.getActivity(
                    context,
                    REQUEST_CODE,
                    Intent(context, HeartbeatSettingsActivity::class.java)
                        .putExtra(HeartbeatSettingsActivity.EXTRA_ASSISTANT_ID, assistantId),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, showIntent), pendingIntent)
            },
            setExactAlarm = { alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent) },
            setInexactAlarm = { alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent) },
        )
        Logging.log(LOG_TAG, "schedule=rearmed assistant=$assistantId triggerAt=$triggerAt mode=${mode.logValue}")
    }

    private fun startHeartbeatService(
        context: Context,
        forceTrigger: Boolean,
        source: String,
        readOnlyTest: Boolean,
        assistantId: String?,
        expectedTriggerAt: Long? = null,
        draft: HeartbeatConfig? = null,
    ): Boolean {
        val intent = Intent(context, HeartbeatForegroundService::class.java)
            .putExtra(HeartbeatForegroundService.EXTRA_TRIGGER, true)
            .putExtra(HeartbeatForegroundService.EXTRA_FORCE_TRIGGER, forceTrigger)
            .putExtra(HeartbeatForegroundService.EXTRA_TRIGGER_SOURCE, source)
            .putExtra(HeartbeatForegroundService.EXTRA_READ_ONLY_TEST, readOnlyTest)
        if (readOnlyTest && draft != null) {
            val test = HeartbeatConfig(
                heartbeatPrompt = draft.heartbeatPrompt,
                maxToolSteps = draft.maxToolSteps,
                generationTimeoutSeconds = draft.generationTimeoutSeconds,
            ).normalized()
            intent.putExtra(HeartbeatForegroundService.EXTRA_TEST_DRAFT, Json.encodeToString(HeartbeatConfig.serializer(), test))
        }
        expectedTriggerAt?.let { intent.putExtra(HeartbeatForegroundService.EXTRA_EXPECTED_TRIGGER_AT, it) }
        val rootStore = HeartbeatConfigStore(context)
        val config = assistantId?.let { rootStore.readForAssistant(it) } ?: rootStore.read()
        intent.putExtra(HeartbeatForegroundService.EXTRA_ASSISTANT_ID, config.assistantId)
        val store = HeartbeatConfigStore(context, config.assistantId)
        store.recordRunStatus(
            phase = HeartbeatRunPhase.QUEUED,
            reason = if (readOnlyTest) HeartbeatRunReason.READ_ONLY_TEST else HeartbeatRunReason.NONE,
            assistantId = config.assistantId,
            triggerSource = source,
        )
        try {
            context.startForegroundService(intent)
        } catch (error: Exception) {
            val detail = error.toHeartbeatDiagnosticDetail(stage = "startForegroundService")
            store.recordRunStatus(
                phase = HeartbeatRunPhase.FAILED,
                detail = detail,
                reason = HeartbeatRunReason.SERVICE_START_FAILURE,
                triggerSource = source,
                completionImpact = if (readOnlyTest) HeartbeatRunImpact.NEUTRAL else HeartbeatRunImpact.FAILURE,
            )
            val retryAtMillis = store.readDiagnostics().nextRetryAtMillis
            Logging.log(LOG_TAG, "service start failed $detail")
            store.close()
            rootStore.close()
            if (!readOnlyTest) HeartbeatNotifications.showFailure(context, retryAtMillis)
            if (!readOnlyTest && config.enabled) {
                scheduleNext(context, config, preserveRegularPlan = true, deferOverdueAutonomousWake = true)
            }
            return false
        }
        store.close()
        rootStore.close()
        return true
    }

    private fun alarmPendingIntent(
        context: Context,
        flag: Int,
        assistantId: String? = null,
    ): PendingIntent? = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, HeartbeatAlarmReceiver::class.java).apply {
            assistantId?.let { putExtra(HeartbeatForegroundService.EXTRA_ASSISTANT_ID, it) }
        },
        flag or PendingIntent.FLAG_IMMUTABLE,
    )
}

class HeartbeatAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        HeartbeatScheduler.onAlarmReceived(context, intent)
    }
}

class HeartbeatBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action == Intent.ACTION_BOOT_COMPLETED) {
            HeartbeatConfigStore(context).run {
                readAllConfigs().forEach { config ->
                    HeartbeatConfigStore(context, config.assistantId).run {
                        updateSentinelState { it.exit(System.currentTimeMillis(), it.pauseReason).invalidate() }
                        recordNextTriggerAt(null)
                        close()
                    }
                }
                close()
            }
        }
        val appContext = context.applicationContext
        if (action == Intent.ACTION_TIMEZONE_CHANGED) HeartbeatScheduler.timeZoneChanged(appContext)
        val pendingResult = runCatching { goAsync() }.getOrNull()
        if (pendingResult != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    if (action == Intent.ACTION_BOOT_COMPLETED) {
                        SentinelReadiness.checkAllAssistantsAsync(appContext)
                    }
                    HeartbeatScheduler.sync(appContext)
                } finally {
                    pendingResult.finish()
                }
            }
        } else {
            HeartbeatScheduler.sync(appContext)
        }
    }
}
