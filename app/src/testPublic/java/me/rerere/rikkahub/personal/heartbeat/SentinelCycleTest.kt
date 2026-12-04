package me.rerere.rikkahub.personal.heartbeat

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class SentinelCycleTest {
    @Test fun observationsKeepShortCycleUntilModelSkips() {
        val config = HeartbeatConfig(enabled = true, sentinel = SentinelConfig(enabled = true))
        var state = SentinelState()
        assertEquals(60, config.forCurrentCycle(state).minIntervalMinutes)
        repeat(4) { index ->
            assertTrue(state.canObserve(100L + index))
            state = Json.decodeSentinelState(Json.encodeToString(state.enter(100L + index)))
            assertEquals(index + 1, state.consecutiveRounds)
            assertEquals(5, config.forCurrentCycle(state).minIntervalMinutes)
        }
        assertTrue(state.canObserve(200))
        val skipped = state.exit(200).copy(ordinaryNotBeforeMillis = 500)
        assertEquals(60, config.forCurrentCycle(skipped).minIntervalMinutes)
        assertFalse(skipped.canObserve(499))
        assertTrue(skipped.canObserve(500))
        assertEquals(1, skipped.enter(500).consecutiveRounds)
    }

    @Test fun enteringSentinelCycleClearsOrdinaryCooldown() {
        val coolingDown = SentinelState(ordinaryNotBeforeMillis = 1_000)
        assertFalse(coolingDown.canObserve(500))

        val entered = coolingDown.enter(500)
        assertTrue(entered.active)
        assertEquals(0, entered.ordinaryNotBeforeMillis)
        assertTrue(entered.canObserve(500))

        val activeWithStaleCooldown = SentinelState(active = true, consecutiveRounds = 1, ordinaryNotBeforeMillis = 1_000)
        assertTrue(activeWithStaleCooldown.canObserve(500))
    }

    @Test fun userActivityExitsSentinelAndRestoresOrdinaryHeartbeatWindow() {
        val observed = SentinelState().enter(100).enter(200)
        val messageAt = 310_000L
        val userReturned = observed.exit(messageAt).invalidate()
        assertEquals(0, userReturned.consecutiveRounds)
        assertFalse(userReturned.active)
        assertEquals(messageAt, userReturned.anchorAtMillis)
        assertEquals(0, userReturned.ordinaryNotBeforeMillis)
        assertNotEquals(observed.revision, userReturned.revision)
        val config = HeartbeatConfig(enabled = true, minIntervalMinutes = 60, maxIntervalMinutes = 180)
        assertEquals(60, config.forCurrentCycle(userReturned).minIntervalMinutes)
        assertEquals(
            messageAt + 60 * 60_000,
            HeartbeatScheduleTiming.nextRegularTriggerAtMillis(
                nowMillis = messageAt,
                delayMinutes = 60,
                anchorAtMillis = messageAt,
                preserveAnchor = true,
            ),
        )
    }

    @Test fun repeatedCallsReuseEvenAFailureWithoutAnotherScreenshot() = runBlocking {
        val observation = SentinelWakeObservation()
        var screenshots = 0
        val failure = listOf<UIMessagePart>(UIMessagePart.Text("device_asleep"))
        val outputs = (1..8).map { async { observation.get { screenshots++; failure } } }.awaitAll()
        assertEquals(1, screenshots)
        assertTrue(outputs.all { it === failure })
    }

    @Test fun pauseAndDisableRestoreOrdinaryParameters() {
        val config = HeartbeatConfig(enabled = true, sentinel = SentinelConfig(enabled = true))
        val paused = SentinelState().enter(10).exit(20, "accessibility_disconnected")
        assertEquals(60, config.forCurrentCycle(paused).minIntervalMinutes)
        assertFalse(paused.canObserve(50))
        assertFalse(config.copy(enabled = false).normalized().sentinel.enabled)
    }

    @Test fun persistedInvalidCountersAreStillRejectedAndPauseStateSurvives() {
        listOf(SentinelState(consecutiveRounds = -1), SentinelState(active = true)).forEach { invalid ->
            assertTrue(runCatching { Json.decodeSentinelState(Json.encodeToString(invalid)) }.isFailure)
        }
        val paused = SentinelState(revision = 9, pauseReason = "accessibility_disconnected")
        assertEquals(paused, Json.decodeSentinelState(Json.encodeToString(paused)))
    }

    @Test fun readinessReportsBothPrerequisitesAndAutoDisablePreservesParameters() {
        val bothMissing = SentinelReadinessCheck(SentinelAccessibilityState.DISABLED, visionReady = false)
        assertFalse(bothMissing.allReady)
        assertTrue(bothMissing.missingAccessibility)
        assertTrue(bothMissing.missingVision)
        assertEquals(SentinelReadinessCheck.REASON_BOTH_UNAVAILABLE, bothMissing.reasonCode)

        assertTrue(bothMissing.shouldAutoDisable)

        val visionOnlyMissing = SentinelReadinessCheck(SentinelAccessibilityState.CONNECTED, visionReady = false)
        assertFalse(visionOnlyMissing.allReady)
        assertEquals(SentinelReadinessCheck.REASON_VISION_REQUIRED, visionOnlyMissing.reasonCode)

        val accessibilityOnlyMissing = SentinelReadinessCheck(SentinelAccessibilityState.UNBOUND, visionReady = true)
        assertFalse(accessibilityOnlyMissing.allReady)
        assertEquals(SentinelReadinessCheck.REASON_ACCESSIBILITY_DISCONNECTED, accessibilityOnlyMissing.reasonCode)
        assertFalse(visionOnlyMissing.shouldAutoDisable)
        assertFalse(accessibilityOnlyMissing.shouldAutoDisable)

        val original = HeartbeatConfig(
            enabled = true,
            minIntervalMinutes = 45,
            maxIntervalMinutes = 120,
            heartbeatPrompt = "keep checking screen",
            sentinel = SentinelConfig(
                enabled = true,
                guideAccepted = true,
                minIntervalMinutes = 3,
                maxIntervalMinutes = 12,
                visionTimeoutSeconds = 45,
                generationTimeoutSeconds = 150,
                verifiedVisionKey = "vision-key-123",
                blockedPackages = setOf("com.bank.app"),
            ),
        )
        val disabled = SentinelReadiness.buildAutoDisabledConfig(original)
        assertTrue(disabled.enabled)
        assertFalse(disabled.sentinel.enabled)
        assertEquals(original.minIntervalMinutes, disabled.minIntervalMinutes)
        assertEquals(original.maxIntervalMinutes, disabled.maxIntervalMinutes)
        assertEquals(original.heartbeatPrompt, disabled.heartbeatPrompt)
        assertEquals(original.sentinel.copy(enabled = false), disabled.sentinel)
    }
}
