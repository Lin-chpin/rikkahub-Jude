package me.rerere.rikkahub.personal.heartbeat

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeartbeatAlarmRecoveryTest {
    private val now = 100_000_000L
    private val runTimeout = 180_000L

    @Test
    fun restartReadsStatusAndPlanFromTheSameAssistantAndNeverPromotesATest() {
        val prefs = TestHeartbeatPreferences()
        val root = HeartbeatConfigStore(prefs.preferences, null) {}
        assertEquals(0, prefs.reads)
        for (id in listOf("a", "b", "test", "disabled")) {
            root.updateForAssistant(HeartbeatConfig(assistantId = id, enabled = id != "disabled"))
            prefs.values["run_phase_$id"] = "QUEUED"
            prefs.values["run_assistant_id_$id"] = id
        }
        prefs.values["run_reason_test"] = "READ_ONLY_TEST"
        prefs.values["next_trigger_at_a"] = now + 1L
        prefs.values["next_trigger_at_b"] = now
        assertEquals("b" to now, root.queuedHeartbeat(now))
        prefs.values.remove("next_trigger_at_b")
        assertEquals("b" to null, root.queuedHeartbeat(now))
        prefs.values["run_phase_b"] = "RUNNING"
        assertNull(root.queuedHeartbeat(now))
        assertEquals("a" to now + 1L, root.queuedHeartbeat(now + 1L))
    }

    @Test
    fun concurrentStoresKeepAllAssistantIdsAndNotifyExistingObservers() {
        val prefs = TestHeartbeatPreferences()
        val ids = (1..8).map { "id$it" }
        val start = CountDownLatch(1)
        val jobs = ids.map { id ->
            thread {
                val store = HeartbeatConfigStore(prefs.preferences, id) {}
                start.await()
                store.update(HeartbeatConfig(assistantId = id, enabled = true))
            }
        }
        start.countDown()
        jobs.forEach { it.join() }
        val store = HeartbeatConfigStore(prefs.preferences, ids.first()) {}
        assertEquals(ids.toSet(), store.readAllConfigs().map { it.assistantId }.toSet())
        val observed = store.config
        assertEquals(true, observed.value.enabled)
        store.update(observed.value.copy(minIntervalMinutes = 8))
        assertEquals(8, observed.value.minIntervalMinutes)
    }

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

private class TestHeartbeatPreferences {
    val values = ConcurrentHashMap<String, Any>()
    var reads = 0
    val preferences = proxy<SharedPreferences> { method, args ->
        when (method) {
            "getBoolean", "getString", "getLong", "getStringSet" -> {
                reads++
                values[args[0] as String] ?: args[1]
            }
            "edit" -> editor()
            else -> error(method)
        }
    }

    private fun editor(): SharedPreferences.Editor {
        val edits = mutableMapOf<String, Any>()
        lateinit var editor: SharedPreferences.Editor
        editor = proxy { method, args ->
            when (method) {
                "putString", "putStringSet", "putBoolean", "putInt", "putLong" ->
                    editor.also { edits[args[0] as String] = requireNotNull(args[1]) }
                "apply", "commit" -> {
                    values.putAll(edits)
                    true
                }
                else -> error(method)
            }
        }
        return editor
    }

    private inline fun <reified T> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args.orEmpty())
        } as T
}
