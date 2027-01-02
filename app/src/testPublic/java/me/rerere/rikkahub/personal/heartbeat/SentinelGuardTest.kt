package me.rerere.rikkahub.personal.heartbeat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentinelGuardTest {
    @Test
    fun manualWakeBypassesCooldownOnly() {
        val paused = SentinelState(ordinaryNotBeforeMillis = 100, pauseReason = "vision_request_failed")
        assertFalse(paused.canObserve(101))
        assertFalse(paused.canObserve(1, bypassCooldown = true))
        assertTrue(paused.copy(pauseReason = null).canObserve(1, bypassCooldown = true))
    }

    @Test
    fun liveRuntimeOptionsKeepTheCurrentSentinelCheck() = runBlocking {
        var allowed = true
        val options = HeartbeatToolPolicy(HeartbeatConfig()).options(HeartbeatExecutionMode.LIVE) {
            if (!allowed) throw CancellationException("obsolete wake")
        }
        options.beforeExecuteGuard()
        allowed = false
        val error = runCatching { options.beforeExecuteGuard() }.exceptionOrNull()
        assertTrue(error is CancellationException)
    }
}
