package me.rerere.rikkahub.service

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class HeartbeatIncomingCallVibrationTest {
    @Test
    fun waveformAlternatesPulsesAndStopsAtDeadline() {
        assertArrayEquals(longArrayOf(0, 450, 650, 100), heartbeatRingWaveform(1_200))
        assertArrayEquals(longArrayOf(0, 200), heartbeatRingWaveform(200))
    }

    @Test
    fun waveformHasNoPulseForExpiredCallsAndCannotOutlastAnInvitation() {
        assertArrayEquals(longArrayOf(), heartbeatRingWaveform(0))
        assertEquals(60_000L, heartbeatRingWaveform(Long.MAX_VALUE).sum())
    }
}
