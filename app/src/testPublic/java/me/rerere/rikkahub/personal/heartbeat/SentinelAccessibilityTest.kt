package me.rerere.rikkahub.personal.heartbeat

import org.junit.Assert.assertEquals
import org.junit.Test

class SentinelAccessibilityTest {
    @Test fun bindingTakesPrecedenceOverSystemSignals() {
        val signals = SentinelAccessibilitySignals(true, false, null)
        assertEquals(SentinelAccessibilityState.CONNECTED, signals.state(inRebindGrace = true))
    }

    @Test fun eitherSystemSourceKeepsAnUnboundServiceEnabled() {
        val managerOnly = SentinelAccessibilitySignals(false, true, null)
        val secureOnly = SentinelAccessibilitySignals(false, false, true)
        assertEquals(SentinelAccessibilityState.UNBOUND, managerOnly.state(inRebindGrace = false))
        assertEquals(SentinelAccessibilityState.UNBOUND, secureOnly.state(inRebindGrace = false))
    }

    @Test fun aMissingSecureReadingDoesNotConfirmDisabled() {
        val signals = SentinelAccessibilitySignals(false, false, null)
        assertEquals(SentinelAccessibilityState.UNBOUND, signals.state(inRebindGrace = false))
    }

    @Test fun negativeSignalsOnlyConfirmDisabledAfterGrace() {
        val signals = SentinelAccessibilitySignals(false, false, false)
        assertEquals(SentinelAccessibilityState.UNBOUND, signals.state(inRebindGrace = true))
        assertEquals(SentinelAccessibilityState.DISABLED, signals.state(inRebindGrace = false))
    }
}
