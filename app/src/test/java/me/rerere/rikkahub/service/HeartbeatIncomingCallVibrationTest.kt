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

    @Test
    fun presenterHandoffUsesOnlyTheRemainingTime() {
        val invitation = VoiceCallInviteDeadline(
            id = "call",
            conversationId = "conversation",
            initiatedAtMillis = 1_000,
            heartbeatCaller = HeartbeatVoiceCallCaller("assistant", "Assistant", "Hello"),
        )

        assertArrayEquals(longArrayOf(0, 450, 650), heartbeatRingWaveform(invitation.remainingMillis(59_900)))
        assertArrayEquals(longArrayOf(0, 150), heartbeatRingWaveform(invitation.remainingMillis(60_850)))
        assertArrayEquals(longArrayOf(), heartbeatRingWaveform(invitation.remainingMillis(61_000)))
    }
}
