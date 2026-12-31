package me.rerere.rikkahub.personal.heartbeat

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.common.android.Logging
import me.rerere.rikkahub.service.VoiceCallSessionRegistry
import org.koin.core.component.KoinComponent
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

class HeartbeatForegroundService : Service(), KoinComponent {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var executionJob: Job? = null
    private var executionWakeLock: HeartbeatWakeLock? = null
    private var executionAssistantId: String? = null
    @Volatile
    private var destroyed = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val handoff = HeartbeatWakeLock.takeHandoff(intent?.getLongExtra(EXTRA_WAKE_TOKEN, 0L) ?: 0L)
        try {
            return handleStart(intent, startId, handoff)
        } finally {
            // Promotion failures, stale alarms and busy starts never transfer ownership to a job.
            if (handoff !== executionWakeLock) handoff?.release()
        }
    }

    private fun handleStart(intent: Intent?, startId: Int, handoff: HeartbeatWakeLock?): Int {
        val borrowed = intent?.action == WATCH
        try {
            HeartbeatNotifications.createChannel(this)
            startForeground(
                HeartbeatNotifications.RUNNING_NOTIFICATION_ID,
                HeartbeatNotifications.serviceNotification(this, generating = executionJob?.isActive == true, silent = borrowed),
            )
        } catch (error: Exception) {
            if (borrowed) {
                borrowing = false
                stopSelf(startId)
                return START_NOT_STICKY
            }
            val detail = error.toHeartbeatDiagnosticDetail(stage = "startForeground")
            val source = intent?.getStringExtra(EXTRA_TRIGGER_SOURCE) ?: "service_start"
            val readOnlyTest = intent?.getBooleanExtra(EXTRA_READ_ONLY_TEST, false) == true
            val targetAssistantId = intent?.getStringExtra(EXTRA_ASSISTANT_ID)
            val store = HeartbeatConfigStore(this, targetAssistantId)
            val config = store.read()
            store.recordRunStatus(
                phase = HeartbeatRunPhase.FAILED,
                detail = detail,
                reason = HeartbeatRunReason.SERVICE_START_FAILURE,
                triggerSource = source,
                completionImpact = if (readOnlyTest) {
                    HeartbeatRunImpact.NEUTRAL
                } else {
                    HeartbeatRunImpact.FAILURE
                },
            )
            val retryAtMillis = store.readDiagnostics().nextRetryAtMillis
            store.close()
            Logging.log(TAG, "foreground promotion failed $detail")
            if (!readOnlyTest) {
                HeartbeatNotifications.showFailure(this, retryAtMillis)
            }
            if (!readOnlyTest && config.enabled) {
                HeartbeatScheduler.scheduleNext(this, config, preserveRegularPlan = true, deferOverdueAutonomousWake = true)
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // A watch-only start must never run queued heartbeats or become sticky after process death.
        if (borrowed) {
            if (!watching && executionJob?.isActive != true && !heartbeatEnabled(this)) stopSelf(startId)
            return START_NOT_STICKY
        }
        borrowing = false
        val triggerRequested = intent?.getBooleanExtra(EXTRA_TRIGGER, false) == true
        val forceTrigger = intent?.getBooleanExtra(EXTRA_FORCE_TRIGGER, false) == true
        val readOnlyTest = intent?.getBooleanExtra(EXTRA_READ_ONLY_TEST, false) == true
        val recoverQueuedRun = HeartbeatConfigStore(this).run {
            val queued = readRunStatus().phase == HeartbeatRunPhase.QUEUED
            val nextTriggerAt = readNextTriggerAt()
            close()
            queued && shouldRecoverQueuedHeartbeat(nextTriggerAt, System.currentTimeMillis())
        }
        if (triggerRequested) {
            requestRun(
                handoff = handoff,
                forceTrigger = forceTrigger,
                source = intent.getStringExtra(EXTRA_TRIGGER_SOURCE).orEmpty(),
                readOnlyTest = readOnlyTest,
                targetAssistantId = intent.getStringExtra(EXTRA_ASSISTANT_ID),
                draft = if (readOnlyTest) intent.getStringExtra(EXTRA_TEST_DRAFT)?.let { raw ->
                    runCatching {
                        kotlinx.serialization.json.Json.decodeFromString(HeartbeatConfig.serializer(), raw)
                    }.getOrNull()
                } else null,
                expectedTriggerAt = intent.getLongExtra(EXTRA_EXPECTED_TRIGGER_AT, 0L).takeIf { it > 0L },
            )
        } else if (recoverQueuedRun) {
            requestRun(
                forceTrigger = false,
                source = "recovery",
                readOnlyTest = false,
                targetAssistantId = HeartbeatConfigStore(this).run {
                    readRunStatus().assistantId.also { close() }
                },
            )
        }
        return START_STICKY
    }

    private fun requestRun(
        forceTrigger: Boolean,
        source: String,
        readOnlyTest: Boolean,
        handoff: HeartbeatWakeLock? = null,
        targetAssistantId: String? = null,
        expectedTriggerAt: Long? = null,
        draft: HeartbeatConfig? = null,
    ) {
        val triggerStore = HeartbeatConfigStore(this, targetAssistantId)
        val triggerConfig = triggerStore.read()
        val regularAt = triggerStore.readRegularTriggerAt()
        triggerStore.close()
        val runAssistantId = targetAssistantId ?: triggerConfig.assistantId
        val executionBusy = executionJob?.isActive == true
        if (executionBusy && runAssistantId == executionAssistantId) return
        if (executionBusy && expectedTriggerAt != null) {
            // Another request may begin after the alarm is queued but before it reaches the service.
            clearQueuedRequest(runAssistantId, source)
            return
        }

        // A user message or settings change can move the plan while the service is starting.
        if (expectedTriggerAt != null && !HeartbeatScheduler.consumePendingTrigger(this, runAssistantId, expectedTriggerAt)) {
            clearQueuedRequest(runAssistantId, source)
            return
        }
        val selectedPlan = if (readOnlyTest || forceTrigger) null else dueAutonomousPlan(
            HeartbeatScheduleStore(this).readForAssistant(runAssistantId), regularAt, System.currentTimeMillis(),
        )
        val autonomousTrigger = selectedPlan != null
        if (VoiceCallSessionRegistry.isActive()) {
            HeartbeatScheduler.skipForVoiceCall(this, triggerConfig, source, readOnlyTest)
            return
        }

        if (executionBusy) {
            val busyStore = HeartbeatConfigStore(this, runAssistantId)
            busyStore.recordRunStatus(
                phase = HeartbeatRunPhase.SKIPPED_BUSY,
                reason = HeartbeatRunReason.HEARTBEAT_ALREADY_RUNNING,
                assistantId = runAssistantId,
                triggerSource = source,
                completionImpact = if (readOnlyTest) {
                    HeartbeatRunImpact.NEUTRAL
                } else {
                    HeartbeatRunImpact.SKIPPED
                },
            )
            busyStore.close()
            return
        }

        val queuedStore = HeartbeatConfigStore(this, runAssistantId)
        val retryTrigger = !readOnlyTest && (
            queuedStore.readDiagnostics().nextRetryAtMillis
                ?.let { retryAt -> retryAt <= System.currentTimeMillis() }
                == true
            )
        queuedStore.recordRunStatus(
            phase = HeartbeatRunPhase.QUEUED,
            reason = if (readOnlyTest) HeartbeatRunReason.READ_ONLY_TEST else HeartbeatRunReason.NONE,
            assistantId = runAssistantId,
            triggerSource = source,
        )
        queuedStore.close()
        if (!readOnlyTest && expectedTriggerAt == null) {
            HeartbeatScheduler.consumePendingTrigger(this, runAssistantId, expectedTriggerAt = null)
        }

        executionAssistantId = runAssistantId
        val wakeLock = handoff ?: HeartbeatWakeLock.create(this)
        executionJob = wakeLock.launch(serviceScope) {
            var store: HeartbeatConfigStore? = null
            var gateAcquired = false
            var privateRun = false
            var sentinelCycleWasActive = false
            val runStartedAtMillis = System.currentTimeMillis()
            try {
                val activeStore = HeartbeatConfigStore(this@HeartbeatForegroundService, runAssistantId)
                store = activeStore
                val config = activeStore.read()
                privateRun = config.sentinel.enabled
                val initialSentinelState = activeStore.readSentinelState()
                sentinelCycleWasActive = initialSentinelState.active
                val executionConfig = config.forCurrentCycle(initialSentinelState)
                val runTimeoutMillis = (draft?.generationTimeoutSeconds ?: executionConfig.generationTimeoutSeconds) * 1_000L
                wakeLock.acquireForRun(runTimeoutMillis)
                if (!config.enabled) {
                    activeStore.recordRunStatus(
                        phase = HeartbeatRunPhase.SKIPPED_DISABLED,
                        reason = HeartbeatRunReason.DISABLED,
                        assistantId = runAssistantId,
                        triggerSource = source,
                        startedAtMillis = runStartedAtMillis,
                        completionImpact = if (readOnlyTest) {
                            HeartbeatRunImpact.NEUTRAL
                        } else {
                            HeartbeatRunImpact.SKIPPED
                        },
                    )
                    stopUnlessWatching()
                    return@launch
                }
                if (runAssistantId != null &&
                    config.assistantId != null &&
                    config.assistantId != runAssistantId
                ) {
                    activeStore.recordRunStatus(
                        phase = HeartbeatRunPhase.SKIPPED_BUSY,
                        reason = HeartbeatRunReason.TARGET_CHANGED,
                        assistantId = runAssistantId,
                        triggerSource = source,
                        startedAtMillis = runStartedAtMillis,
                        completionImpact = if (readOnlyTest) {
                            HeartbeatRunImpact.NEUTRAL
                        } else {
                            HeartbeatRunImpact.SKIPPED
                        },
                    )
                    return@launch
                }
                if (config.sentinel.enabled && !autonomousTrigger && !readOnlyTest) activeStore.updateSentinelDiagnostics {
                    it.begin(runStartedAtMillis, source)
                }
                when (
                    HeartbeatExecutionGate.tryAcquire(
                        store = activeStore,
                        claimAt = runStartedAtMillis,
                        minimumMinutes = config.nightIntervalMinutes(initialSentinelState, activeStore.isGoodNightActive())
                            ?: executionConfig.minIntervalMinutes,
                        bypassMinimumInterval = forceTrigger || autonomousTrigger || retryTrigger,
                        recordClaim = !readOnlyTest && !autonomousTrigger,
                    )
                ) {
                    HeartbeatGateResult.ALREADY_RUNNING -> {
                        activeStore.recordRunStatus(
                            phase = HeartbeatRunPhase.SKIPPED_BUSY,
                            reason = HeartbeatRunReason.HEARTBEAT_ALREADY_RUNNING,
                            assistantId = runAssistantId,
                            triggerSource = source,
                            startedAtMillis = runStartedAtMillis,
                            completionImpact = if (readOnlyTest) {
                                HeartbeatRunImpact.NEUTRAL
                            } else {
                                HeartbeatRunImpact.SKIPPED
                            },
                        )
                        return@launch
                    }
                    HeartbeatGateResult.TOO_SOON -> {
                        activeStore.recordRunStatus(
                            phase = HeartbeatRunPhase.SKIPPED_BUSY,
                            reason = HeartbeatRunReason.MINIMUM_INTERVAL,
                            assistantId = runAssistantId,
                            triggerSource = source,
                            startedAtMillis = runStartedAtMillis,
                            completionImpact = if (readOnlyTest) {
                                HeartbeatRunImpact.NEUTRAL
                            } else {
                                HeartbeatRunImpact.SKIPPED
                            },
                        )
                        return@launch
                    }
                    HeartbeatGateResult.ACQUIRED -> Unit
                }
                gateAcquired = true
                val canObserveThisWake = config.sentinel.enabled && !autonomousTrigger && !readOnlyTest
                val wakeScreenBlock = if (canObserveThisWake) {
                    SentinelCaptureService.unavailableReason(this@HeartbeatForegroundService)
                } else {
                    null
                }
                val shortCycleLimitReached = if (canObserveThisWake && sentinelCycleWasActive) {
                    var limitReached = false
                    activeStore.updateSentinelState { current ->
                        if (!current.active || current.revision != initialSentinelState.revision) {
                            current
                        } else if (wakeScreenBlock != null) {
                            current.exitBlockedObservation(runStartedAtMillis)
                        } else {
                            current.startShortWake(runStartedAtMillis, config.minIntervalMinutes).also {
                                limitReached = !it.active
                            }
                        }
                    }
                    limitReached
                } else {
                    false
                }
                activeStore.recordRunStatus(
                    phase = HeartbeatRunPhase.RUNNING,
                    reason = if (readOnlyTest) {
                        HeartbeatRunReason.READ_ONLY_TEST
                    } else {
                        HeartbeatRunReason.NONE
                    },
                    assistantId = runAssistantId,
                    triggerSource = source,
                    startedAtMillis = runStartedAtMillis,
                )
                HeartbeatNotifications.updateServiceStatus(this@HeartbeatForegroundService, generating = true)

                if (privateRun) Logging.log(TAG, "run=$runStartedAtMillis event=start")
                val runDeadline = TimeSource.Monotonic.markNow() + runTimeoutMillis.milliseconds
                val result = withTimeout(runTimeoutMillis) {
                    HeartbeatGenerationWorkflow(this@HeartbeatForegroundService).run(
                        config = config,
                        runDeadline = runDeadline,
                        testDraft = draft,
                        selectedPlan = selectedPlan,
                        mode = if (readOnlyTest) {
                            HeartbeatExecutionMode.READ_ONLY_TEST
                        } else {
                            HeartbeatExecutionMode.LIVE
                        },
                        manualTrigger = !readOnlyTest && source == "manual",
                        runStartedAtMillis = runStartedAtMillis,
                        shortCycleLimitReached = shortCycleLimitReached,
                        wakeScreenBlock = wakeScreenBlock,
                    )
                }
                val completionImpact = result.toRunImpact(readOnlyTest)
                activeStore.recordRunStatus(
                    phase = result.toRunPhase(),
                    detail = result.detail,
                    reason = result.reason,
                    assistantId = runAssistantId,
                    triggerSource = source,
                    startedAtMillis = runStartedAtMillis,
                    completionImpact = completionImpact,
                )
                if (completionImpact == HeartbeatRunImpact.FAILURE && !readOnlyTest) {
                    HeartbeatNotifications.showFailure(
                        context = this@HeartbeatForegroundService,
                        nextRetryAtMillis = activeStore.readDiagnostics().nextRetryAtMillis,
                    )
                }
            } catch (error: TimeoutCancellationException) {
                val detail = if (privateRun) error.toPrivateHeartbeatDiagnosticDetail(
                    store?.readSentinelDiagnostics().generationFailureStage(runStartedAtMillis),
                ) else null
                if (detail != null) Logging.log(TAG, "run=$runStartedAtMillis $detail")
                store?.recordRunStatus(
                    phase = HeartbeatRunPhase.TIMED_OUT,
                    detail = detail,
                    reason = HeartbeatRunReason.TIMEOUT,
                    assistantId = runAssistantId,
                    triggerSource = source,
                    startedAtMillis = runStartedAtMillis,
                    completionImpact = if (readOnlyTest) {
                        HeartbeatRunImpact.NEUTRAL
                    } else {
                        HeartbeatRunImpact.FAILURE
                    },
                )
                if (!readOnlyTest) {
                    HeartbeatNotifications.showFailure(
                        context = this@HeartbeatForegroundService,
                        nextRetryAtMillis = store?.readDiagnostics()?.nextRetryAtMillis,
                    )
                }
                Log.e(TAG, "Heartbeat generation timed out", error)
            } catch (error: CancellationException) {
                store?.recordRunStatus(
                    phase = HeartbeatRunPhase.CANCELLED,
                    reason = HeartbeatRunReason.CANCELLED,
                    assistantId = runAssistantId,
                    triggerSource = source,
                    startedAtMillis = runStartedAtMillis,
                    completionImpact = if (readOnlyTest) {
                        HeartbeatRunImpact.NEUTRAL
                    } else {
                        HeartbeatRunImpact.SKIPPED
                    },
                )
                Log.d(TAG, "Heartbeat generation cancelled")
                throw error
            } catch (error: Exception) {
                val detail = if (privateRun) error.toPrivateHeartbeatDiagnosticDetail(
                    store?.readSentinelDiagnostics().generationFailureStage(runStartedAtMillis),
                ) else buildString {
                    append(error::class.simpleName ?: "Throwable")
                    HeartbeatFailureClassifier.httpStatusCode(error)?.let { append(" http_status=$it") }
                }
                if (privateRun) Log.e(TAG, "Heartbeat generation failed $detail")
                else Log.e(TAG, "Heartbeat generation failed", error)
                Logging.log(TAG, "run=$runStartedAtMillis $detail")
                store?.recordRunStatus(
                    phase = HeartbeatRunPhase.FAILED,
                    detail = detail,
                    reason = HeartbeatFailureClassifier.classify(error),
                    assistantId = runAssistantId,
                    triggerSource = source,
                    startedAtMillis = runStartedAtMillis,
                    completionImpact = if (readOnlyTest) {
                        HeartbeatRunImpact.NEUTRAL
                    } else {
                        HeartbeatRunImpact.FAILURE
                    },
                )
                if (!readOnlyTest) {
                    HeartbeatNotifications.showFailure(
                        context = this@HeartbeatForegroundService,
                        nextRetryAtMillis = store?.readDiagnostics()?.nextRetryAtMillis,
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    if (gateAcquired) {
                        HeartbeatExecutionGate.release()
                    }
                    if (!destroyed) {
                        HeartbeatNotifications.updateServiceStatus(
                            this@HeartbeatForegroundService,
                            generating = false,
                        )
                    }
                    store?.let { activeStore ->
                        if (privateRun && !autonomousTrigger && !readOnlyTest) activeStore.updateSentinelDiagnostics {
                            if (it.wakeStartedAtMillis == runStartedAtMillis && it.phase == "waking") {
                                val status = activeStore.runStatus.value
                                val failed = status.phase in setOf(HeartbeatRunPhase.FAILED, HeartbeatRunPhase.TIMED_OUT)
                                it.complete(if (failed) "wake_failed" else "not_called", if (status.phase in setOf(HeartbeatRunPhase.SENT, HeartbeatRunPhase.PASS)) "ai_skipped" else status.reason.name.lowercase(), System.currentTimeMillis(), false, failed)
                            } else it
                        }
                        val latest = activeStore.read()
                        val sentinelCycleEnded = sentinelCycleWasActive && !activeStore.readSentinelState().active
                        // A diagnostic run must not consume, replace, or cancel the live alarm plan.
                        if (!readOnlyTest) {
                            if (latest.enabled) {
                                HeartbeatScheduler.scheduleNext(
                                    this@HeartbeatForegroundService,
                                    latest,
                                    intervalAnchorAtMillis = runStartedAtMillis,
                                    autonomousRun = autonomousTrigger,
                                    deferOverdueAutonomousWake = autonomousTrigger &&
                                        activeStore.runStatus.value.phase !in setOf(HeartbeatRunPhase.PASS, HeartbeatRunPhase.SENT),
                                    preserveRegularPlan = !sentinelCycleEnded && (
                                        autonomousTrigger || retryTrigger || activeStore.lastUserMessageAt() > runStartedAtMillis
                                    ),
                                )
                            } else {
                                HeartbeatScheduler.cancel(this@HeartbeatForegroundService, runAssistantId)
                                stopUnlessWatching()
                            }
                        }
                        activeStore.close()
                    }
                }
            }
        }.also { job ->
            executionWakeLock = wakeLock
            val appContext = applicationContext
            job.invokeOnCompletion { HeartbeatScheduler.rearmEarliest(appContext) }
        }
    }

    private fun clearQueuedRequest(assistantId: String?, source: String) {
        HeartbeatConfigStore(this, assistantId).run {
            val status = readRunStatus()
            if (status.phase == HeartbeatRunPhase.QUEUED && status.triggerSource == source) {
                recordRunStatus(
                    phase = HeartbeatRunPhase.CANCELLED,
                    reason = HeartbeatRunReason.CANCELLED,
                    triggerSource = source,
                )
            }
            close()
        }
        HeartbeatScheduler.rearmEarliest(this)
    }

    private fun stopUnlessWatching() {
        if (watching) {
            borrowing = true
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        borrowing = false
        destroyed = true
        executionJob?.cancel()
        executionWakeLock?.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_TRIGGER = "trigger"
        internal const val EXTRA_WAKE_TOKEN = "wake_token"
        const val EXTRA_FORCE_TRIGGER = "force_trigger"
        const val EXTRA_TRIGGER_SOURCE = "trigger_source"
        const val EXTRA_TEST_DRAFT = "test_draft"
        const val EXTRA_READ_ONLY_TEST = "read_only_test"
        const val EXTRA_ASSISTANT_ID = "assistant_id"
        const val EXTRA_EXPECTED_TRIGGER_AT = "expected_trigger_at"
        private const val TAG = "HeartbeatForeground"

        private const val WATCH = "heartbeat.watch"
        @Volatile private var watching = false
        @Volatile private var borrowing = false

        private fun heartbeatEnabled(context: Context) = HeartbeatConfigStore(context).run {
            try { readAllConfigs().any { it.enabled } } finally { close() }
        }

        @Synchronized
        internal fun watch(context: Context, active: Boolean) {
            watching = active && !me.rerere.rikkahub.service.UsageReminderService.foreground.value
            if (watching && !borrowing && !heartbeatEnabled(context)) {
                borrowing = true
                try {
                    androidx.core.content.ContextCompat.startForegroundService(
                        context, Intent(context, HeartbeatForegroundService::class.java).setAction(WATCH)
                    )
                } catch (_: RuntimeException) {
                    // Android may deny background promotion. The next foreground transition retries.
                    borrowing = false
                }
            } else if (!watching && borrowing) {
                borrowing = false
                if (!heartbeatEnabled(context)) stopPersistent(context)
            }
        }

        @Synchronized
        fun stopPersistent(context: Context) {
            if (watching) {
                watch(context, true)
                return
            }
            context.stopService(Intent(context, HeartbeatForegroundService::class.java))
        }
    }
}

internal fun shouldRecoverQueuedHeartbeat(nextTriggerAt: Long?, now: Long): Boolean =
    nextTriggerAt == null || nextTriggerAt <= now

private fun HeartbeatGenerationResult.toRunPhase(): HeartbeatRunPhase = when (outcome) {
    HeartbeatGenerationOutcome.SENT -> HeartbeatRunPhase.SENT
    HeartbeatGenerationOutcome.PASS -> HeartbeatRunPhase.PASS
    HeartbeatGenerationOutcome.PENDING_USER -> HeartbeatRunPhase.SKIPPED_PENDING_USER
    HeartbeatGenerationOutcome.BUSY -> HeartbeatRunPhase.SKIPPED_BUSY
    HeartbeatGenerationOutcome.NO_MODEL -> HeartbeatRunPhase.SKIPPED_NO_MODEL
    HeartbeatGenerationOutcome.TESTED -> HeartbeatRunPhase.TESTED
}

private fun HeartbeatGenerationResult.toRunImpact(readOnlyTest: Boolean): HeartbeatRunImpact {
    if (readOnlyTest) return HeartbeatRunImpact.NEUTRAL
    return when (outcome) {
        HeartbeatGenerationOutcome.SENT,
        HeartbeatGenerationOutcome.PASS,
        -> HeartbeatRunImpact.SUCCESS
        HeartbeatGenerationOutcome.NO_MODEL -> HeartbeatRunImpact.FAILURE
        HeartbeatGenerationOutcome.PENDING_USER,
        HeartbeatGenerationOutcome.BUSY,
        -> HeartbeatRunImpact.SKIPPED
        HeartbeatGenerationOutcome.TESTED -> HeartbeatRunImpact.NEUTRAL
    }
}

private enum class HeartbeatGateResult {
    ACQUIRED,
    ALREADY_RUNNING,
    TOO_SOON,
}

private object HeartbeatExecutionGate {
    private val running = AtomicBoolean(false)
    private val claimLock = Any()

    fun tryAcquire(
        store: HeartbeatConfigStore,
        claimAt: Long,
        minimumMinutes: Int,
        bypassMinimumInterval: Boolean,
        recordClaim: Boolean,
    ): HeartbeatGateResult {
        if (!running.compareAndSet(false, true)) return HeartbeatGateResult.ALREADY_RUNNING
        val claimed = synchronized(claimLock) {
            if (!bypassMinimumInterval && !minimumIntervalReached(store.lastClaimAt(), claimAt, minimumMinutes)) {
                false
            } else {
                if (recordClaim) store.recordLastClaimAt(claimAt)
                true
            }
        }
        if (!claimed) running.set(false)
        return if (claimed) HeartbeatGateResult.ACQUIRED else HeartbeatGateResult.TOO_SOON
    }

    fun release() {
        running.set(false)
    }
}
