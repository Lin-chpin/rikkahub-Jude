package me.rerere.rikkahub.personal.heartbeat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentinelAccessibilityTest {
    @Test fun bindingTakesPrecedenceOverSystemSignals() {
        val signals = SentinelAccessibilitySignals(true, false, false, false)
        assertEquals(SentinelAccessibilityState.CONNECTED, signals.state(inRebindGrace = true))
    }

    @Test fun eitherSystemSourceKeepsAnUnboundServiceEnabled() {
        val managerOnly = SentinelAccessibilitySignals(false, true, false, false)
        val secureOnly = SentinelAccessibilitySignals(false, false, true, true)
        assertEquals(SentinelAccessibilityState.UNBOUND, managerOnly.state(inRebindGrace = false))
        assertEquals(SentinelAccessibilityState.UNBOUND, secureOnly.state(inRebindGrace = false))
    }

    @Test fun aMissingSecureReadingDoesNotConfirmDisabled() {
        val signals = SentinelAccessibilitySignals(false, false, false, false)
        assertEquals(SentinelAccessibilityState.UNBOUND, signals.state(inRebindGrace = false))
    }

    @Test fun negativeSignalsOnlyConfirmDisabledAfterGrace() {
        val signals = SentinelAccessibilitySignals(false, false, false, true)
        assertEquals(SentinelAccessibilityState.UNBOUND, signals.state(inRebindGrace = true))
        assertEquals(SentinelAccessibilityState.DISABLED, signals.state(inRebindGrace = false))
    }

    @Test fun nullEnabledServicesIsReadableAndConfirmsDisabledAfterGrace() {
        val signals = readSignals(services = { null }, enabled = { 1 })
        assertTrue(signals.settingsSecureReadable)
        assertFalse(signals.settingsSecureFound)
        assertEquals(SentinelAccessibilityState.UNBOUND, signals.state(inRebindGrace = true))
        assertEquals(SentinelAccessibilityState.DISABLED, signals.state(inRebindGrace = false))
    }

    @Test fun masterSwitchOffIgnoresAStaleEnabledServiceList() {
        val signals = readSentinelAccessibilitySignals(false, true, { "target" }, { 0 }) { it == "target" }
        assertTrue(signals.settingsSecureReadable)
        assertFalse(signals.settingsSecureFound)
        assertEquals(SentinelAccessibilityState.UNBOUND, signals.state(inRebindGrace = true))
        assertEquals(SentinelAccessibilityState.DISABLED, signals.state(inRebindGrace = false))
    }

    @Test fun readFailureCannotConfirmDisabled() {
        val signals = readSignals(services = { throw SecurityException("unavailable") }, enabled = { 0 })
        assertFalse(signals.settingsSecureReadable)
        assertEquals(SentinelAccessibilityState.UNBOUND, signals.state(inRebindGrace = false))
    }

    private fun readSignals(services: () -> String?, enabled: () -> Int) =
        readSentinelAccessibilitySignals(false, false, services, enabled) { it == "target" }
}
