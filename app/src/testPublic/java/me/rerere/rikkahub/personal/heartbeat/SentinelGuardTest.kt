package me.rerere.rikkahub.personal.heartbeat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.Tool
import org.junit.Assert.assertEquals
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
    fun everyExecutionRechecksEvenAfterAnotherToolSucceeded() = runBlocking {
        var allowed = true
        var writes = 0
        val tool = Tool("usage_lock_control", "test", execute = { writes++; emptyList() })
        val wrapped = guardHeartbeatTools(listOf(tool)) {
            if (!allowed) throw CancellationException("obsolete wake")
        }.single()
        wrapped.execute(JsonObject(emptyMap()))
        allowed = false
        val error = runCatching { wrapped.execute(JsonObject(emptyMap())) }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(1, writes)
    }
}
