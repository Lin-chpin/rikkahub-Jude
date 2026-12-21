package me.rerere.rikkahub.personal.heartbeat

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticValue
import me.rerere.common.http.privateRequestFailure
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class HeartbeatFailureDiagnosticsTest {
    @Test fun heartbeatStatusDiagnosticFieldsKeepPhaseAndSafeContext() {
        val fields = heartbeatRunDiagnosticFields(
            phase = HeartbeatRunPhase.FAILED,
            reason = HeartbeatRunReason.SERVER_ERROR,
            triggerSource = "alarm",
            durationMillis = 1_250,
        )

        assertEquals(DiagnosticValue.EnumValue("failed"), fields[DiagnosticField.STATE])
        assertEquals(DiagnosticValue.EnumValue("server_error"), fields[DiagnosticField.REASON])
        assertEquals(DiagnosticValue.EnumValue("alarm"), fields[DiagnosticField.SOURCE])
        assertEquals(DiagnosticValue.NumberValue(1_250), fields[DiagnosticField.DURATION_MS])
    }

    @Test fun userActivityClearsRetryTimeAndPreservesFailureDiagnosticsBeforeRescheduling() {
        val message = UIMessage(
            role = MessageRole.USER,
            parts = emptyList(),
            createdAt = LocalDateTime(2026, 11, 30, 21, 12, 32),
        )
        val messageAtMillis = message.createdAt
            .toInstant(TimeZone.currentSystemDefault())
            .toEpochMilliseconds()
        val failed = HeartbeatRunDiagnostics(
            consecutiveFailures = 3,
            lastFailureAtMillis = messageAtMillis - 60_000,
            lastFailureReason = HeartbeatRunReason.SERVER_ERROR,
            lastFailureDetail = "http_status=400 provider_status=INVALID_ARGUMENT",
            nextRetryAtMillis = messageAtMillis + 5 * 60_000,
        )
        val config = HeartbeatConfig(
            enabled = true,
            minIntervalMinutes = 60,
            maxIntervalMinutes = 180,
            assistantId = "assistant",
        )
        val store = RecordingActivityStore(config, failed)
        var scheduled: Pair<HeartbeatConfig, Long>? = null

        HeartbeatUserActivity.recordUserMessage(
            message = message,
            nowMillis = messageAtMillis,
            store = store,
        ) { scheduledConfig, anchorAtMillis ->
            assertNull(store.diagnostics.nextRetryAtMillis)
            scheduled = scheduledConfig to anchorAtMillis
        }

        val regularTriggerAt = HeartbeatScheduleTiming.nextRegularTriggerAtMillis(
            nowMillis = messageAtMillis,
            delayMinutes = config.minIntervalMinutes.toLong(),
            anchorAtMillis = messageAtMillis,
            preserveAnchor = true,
        )
        val nextTriggerAt = HeartbeatScheduleTiming.earliestRetryOrRegularTriggerAtMillis(
            nowMillis = messageAtMillis,
            retryAtMillis = store.diagnostics.nextRetryAtMillis,
            regularTriggerAtMillis = regularTriggerAt,
        )

        assertEquals(config, scheduled?.first)
        assertEquals(messageAtMillis, scheduled?.second)
        assertTrue(store.closed)
        assertEquals(failed.consecutiveFailures, store.diagnostics.consecutiveFailures)
        assertEquals(failed.lastFailureAtMillis, store.diagnostics.lastFailureAtMillis)
        assertEquals(failed.lastFailureReason, store.diagnostics.lastFailureReason)
        assertEquals(failed.lastFailureDetail, store.diagnostics.lastFailureDetail)
        assertEquals(regularTriggerAt, nextTriggerAt)
        assertTrue(nextTriggerAt >= messageAtMillis + 60 * 60_000)
        assertTrue(nextTriggerAt > failed.nextRetryAtMillis!!)
    }

    @Test fun userActivityDoesNotScheduleWhenHeartbeatIsDisabled() {
        val store = RecordingActivityStore(
            config = HeartbeatConfig(enabled = false),
            diagnostics = HeartbeatRunDiagnostics(nextRetryAtMillis = 123L),
        )
        var scheduled = false

        HeartbeatUserActivity.recordUserMessage(
            message = UIMessage.user("晚安"),
            nowMillis = System.currentTimeMillis(),
            store = store,
            scheduleNext = { _, _ -> scheduled = true },
        )

        assertFalse(scheduled)
        assertFalse(store.isGoodNightActive())
        assertTrue(store.closed)
        assertNull(store.diagnostics.nextRetryAtMillis)
    }

    @Test fun stagesBelongToCurrentWakeAndDistinguishObservationFromMainFollowup() {
        val diagnostics = SentinelDiagnostics().begin(100L, "manual")
        assertEquals("main_decision", diagnostics.generationFailureStage(100L))
        val observing = diagnostics.copy(phase = "observing", toolCalled = true)
        assertEquals("observation", observing.generationFailureStage(100L))
        val observed = observing.complete("observed", "observed", 200L, true)
        assertEquals("main_followup", observed.generationFailureStage(100L))
        assertEquals("main_decision", observed.generationFailureStage(300L))
    }

    @Test fun quotaCountersAndRetrySecondsAreNotMisclassifiedAsHttpStatuses() {
        listOf(429 to HeartbeatRunReason.RATE_LIMITED, 500 to HeartbeatRunReason.SERVER_ERROR).forEach { (status, reason) ->
            Response.Builder().request(Request.Builder().url("https://example.com").build())
                .protocol(Protocol.HTTP_1_1).code(status).message("error")
                .header("Retry-After", "401").header("x-ratelimit-limit-tokens", "42900")
                .body("""{"error":{"message":"secret"}}""".toResponseBody()).build().use {
                    val error = privateRequestFailure(null, status, it)
                    assertEquals(reason, HeartbeatFailureClassifier.classify(error))
                    val detail = error.toPrivateHeartbeatDiagnosticDetail("main_followup")
                    assertTrue(detail.contains("stage=main_followup http_status=$status"))
                    assertTrue(detail.contains("retry_after_seconds=401.0"))
                    assertFalse(detail.contains("secret"))
                }
        }
    }

    private class RecordingActivityStore(
        private val config: HeartbeatConfig,
        var diagnostics: HeartbeatRunDiagnostics,
    ) : HeartbeatUserActivityStore {
        private var goodNightActive = false
        private var desireState = HeartbeatDesireState()
        var closed = false
            private set

        override fun isGoodNightActive() = goodNightActive
        override fun setLastUserMessageAt(timestampMillis: Long) = Unit
        override fun readDesireState() = desireState
        override fun recordDesireState(state: HeartbeatDesireState) {
            desireState = state
        }
        override fun setGoodNightActive(active: Boolean) {
            goodNightActive = active
        }
        override fun setGoodNightNoUsageRuns(runs: Int) = Unit
        override fun setGoodNightCheckedAt(timestampMillis: Long) = Unit
        override fun read() = config
        override fun clearPendingRetry() {
            diagnostics = diagnostics.clearPendingRetryAfterUserActivity()
        }
        override fun close() {
            closed = true
        }
    }
}
