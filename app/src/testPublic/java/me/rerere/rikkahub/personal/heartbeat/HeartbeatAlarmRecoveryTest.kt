package me.rerere.rikkahub.personal.heartbeat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeartbeatAlarmRecoveryTest {
    private val now = 100_000_000L
    private val runTimeout = 180_000L

    @Test
    fun overdueAssistantsKeepTheirPlansAndCatchUpInOrder() {
        val first = HeartbeatAlarmPlan(HeartbeatConfig(assistantId = "first"), now - 2L, null)
        val second = HeartbeatAlarmPlan(HeartbeatConfig(assistantId = "second"), now - 1L, null)
        val dispatched = mutableListOf<Pair<String?, Long>>()
        val dispatch: (HeartbeatConfig, Long) -> Boolean = { config, triggerAt ->
            dispatched += config.assistantId to triggerAt
            true
        }
        recoverOverdueHeartbeats(listOf(second, first), now, dispatch)
        assertEquals(listOf("first" to now - 2L), dispatched)

        val leaseDeadline = now + runTimeout
        val running = first.copy(triggerAt = null, activeUntil = leaseDeadline)
        recoverOverdueHeartbeats(listOf(second, running), now + 1L, dispatch)
        assertEquals(listOf("first" to now - 2L), dispatched)
        assertEquals(second.config to leaseDeadline, nextHeartbeatAlarm(listOf(second, running), now, 1_000L))

        val completed = first.copy(triggerAt = now + runTimeout)
        assertEquals(second.config to now + 1_000L, nextHeartbeatAlarm(listOf(second, completed), now, 1_000L))
        recoverOverdueHeartbeats(listOf(second, completed), now, dispatch)
        assertEquals(listOf("first" to now - 2L, "second" to now - 1L), dispatched)
    }

    @Test
    fun expiredAlarmDispatchesOnceAcrossRepeatedSyncAndAlarmDelivery() {
        var status = HeartbeatRunStatus()
        var dispatches = 0
        repeat(2) {
            recoverOverdueHeartbeat(
                triggerAt = now - 8 * 60 * 60 * 1_000L,
                now = now,
                status = status,
                runTimeoutMillis = runTimeout,
                isVoiceCallActive = { false },
                onVoiceCallBlocked = { error("Voice call is inactive") },
                dispatch = {
                    dispatches++
                    status = HeartbeatRunStatus(phase = HeartbeatRunPhase.QUEUED, updatedAtMillis = now)
                    true
                },
            )
        }
        assertEquals(1, dispatches)
    }

    @Test
    fun runningBlocksRecoveryUntilTheRunTimeout() {
        val running = HeartbeatRunStatus(
            phase = HeartbeatRunPhase.RUNNING,
            startedAtMillis = now - runTimeout + 1L,
            updatedAtMillis = now,
        )
        assertEquals(now + 1L, running.activeUntil(now, runTimeout))
        assertEquals(0, recoveryDispatches(now, running))
        assertEquals(1, recoveryDispatches(now + 1L, running))
    }

    @Test
    fun staleQueueAndClockRollbackDoNotBlockRecovery() {
        val queued = HeartbeatRunStatus(phase = HeartbeatRunPhase.QUEUED, updatedAtMillis = now - 30_000L)
        assertEquals(1, recoveryDispatches(now, queued))
        assertNull(queued.copy(updatedAtMillis = now + 1L).activeUntil(now, runTimeout))
    }

    @Test
    fun voiceCallReplansOnlyWhenAlarmIsDue() {
        var skips = 0
        listOf(now + 1L, now).forEach { triggerAt ->
            recoverOverdueHeartbeat(
                triggerAt = triggerAt,
                now = now,
                status = HeartbeatRunStatus(),
                runTimeoutMillis = runTimeout,
                isVoiceCallActive = { true },
                onVoiceCallBlocked = { skips++ },
                dispatch = { error("Voice call is active") },
            )
        }
        assertEquals(1, skips)
    }

    private fun recoveryDispatches(time: Long, status: HeartbeatRunStatus): Int {
        var dispatches = 0
        recoverOverdueHeartbeat(
            triggerAt = now,
            now = time,
            status = status,
            runTimeoutMillis = runTimeout,
            isVoiceCallActive = { false },
            onVoiceCallBlocked = { error("Voice call is inactive") },
            dispatch = {
                dispatches++
                true
            },
        )
        return dispatches
    }
}
