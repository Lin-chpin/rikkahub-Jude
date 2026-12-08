package me.rerere.rikkahub.personal.heartbeat

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class SentinelCycleTest {
    @Test fun oneLookRequiresAnExplicitBooleanToKeepTheShortCycle() {
        val config = HeartbeatConfig(enabled = true, sentinel = SentinelConfig(enabled = true))
        assertFalse(sentinelKeepsShortCycle(null))
        assertFalse(sentinelKeepsShortCycle(JsonPrimitive(false)))
        assertFalse(sentinelKeepsShortCycle(JsonPrimitive("true")))
        assertTrue(sentinelKeepsShortCycle(JsonPrimitive(true)))

        val ordinary = SentinelState()
        assertEquals(ordinary, ordinary.finishObservation(100, keepShortCycle = false))
        val active = ordinary.finishObservation(100, keepShortCycle = true)
        assertEquals(5, config.forCurrentCycle(active).minIntervalMinutes)
        val oneLook = active.startShortWake(200, ordinaryMinimumMinutes = 60)
            .finishObservation(250, keepShortCycle = false)
        assertFalse(oneLook.active)
        assertEquals(60, config.forCurrentCycle(oneLook).minIntervalMinutes)
        assertEquals(250L, oneLook.anchorAtMillis)
    }

    @Test fun thirdShortWakeRestoresOrdinaryCadenceEvenWithoutAToolResult() {
        val config = HeartbeatConfig(enabled = true, maxIntervalMinutes = 120, sentinel = SentinelConfig(enabled = true))
        var state = SentinelState().finishObservation(100, keepShortCycle = true)
        assertEquals(1, state.consecutiveRounds)
        repeat(2) { index ->
            state = state.startShortWake(200L + index, ordinaryMinimumMinutes = 60)
            state = Json.decodeSentinelState(Json.encodeToString(state))
            assertEquals(index + 2, state.consecutiveRounds)
            assertEquals(5, config.forCurrentCycle(state).minIntervalMinutes)
        }

        val limited = state.startShortWake(400, ordinaryMinimumMinutes = 60)
        assertFalse(limited.active)
        assertEquals(0, limited.consecutiveRounds)
        assertEquals(60, config.forCurrentCycle(limited).minIntervalMinutes)
        assertEquals(120, config.forCurrentCycle(limited).maxIntervalMinutes)
        val nextOrdinaryWake = 400 + 60 * 60_000L
        assertEquals(nextOrdinaryWake, limited.ordinaryNotBeforeMillis)
        assertEquals(limited, limited.finishObservation(500, keepShortCycle = true))
        assertFalse(limited.canObserve(nextOrdinaryWake - 1))
        assertTrue(limited.finishObservation(nextOrdinaryWake, keepShortCycle = true).active)
    }

    @Test fun blockedScreenImmediatelyExitsTheShortCycleWithoutPausingTheSentinel() {
        val config = HeartbeatConfig(enabled = true, maxIntervalMinutes = 120, sentinel = SentinelConfig(enabled = true))
        val active = SentinelState().enter(100)
        val blocked = active.exitBlockedObservation(150)
        assertFalse(blocked.active)
        assertEquals(150L, blocked.anchorAtMillis)
        assertNull(blocked.pauseReason)
        assertEquals(60, config.forCurrentCycle(blocked).minIntervalMinutes)
        assertEquals(120, config.forCurrentCycle(blocked).maxIntervalMinutes)
        assertEquals(blocked, blocked.exitBlockedObservation(160))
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
