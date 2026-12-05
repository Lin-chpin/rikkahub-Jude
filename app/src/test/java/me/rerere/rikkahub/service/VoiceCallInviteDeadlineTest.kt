package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallInviteDeadlineTest {
    @Test fun openingThePageLateDoesNotStartAnotherThirtySeconds() {
        val invite = VoiceCallInviteDeadline("call", "conversation", initiatedAtMillis = 1_000)
        assertEquals(30_000, invite.remainingMillis(1_000))
        assertEquals(5_000, invite.remainingMillis(26_000))
        assertEquals(0, invite.remainingMillis(31_000))
        assertEquals("missed", invite.effectiveStatus(31_000))
        assertEquals("answered", invite.copy(status = "answered").effectiveStatus(90_000))
        assertEquals("declined", invite.copy(status = "declined").effectiveStatus(90_000))
    }

    @Test fun heartbeatUsesOriginalSixtySecondDeadlineAcrossEntryPoints() {
        val invite = VoiceCallInviteDeadline(
            id = "call",
            conversationId = "conversation",
            toolCallId = "call",
            initiatedAtMillis = 1_000,
            heartbeatCaller = HeartbeatVoiceCallCaller("assistant", "Assistant", "Hello"),
        )

        assertEquals(60_000L, invite.remainingMillis(1_000))
        assertEquals(30_000L, invite.remainingMillis(31_000))
        assertEquals("pending", invite.effectiveStatus(60_999))
        assertEquals(0L, invite.remainingMillis(61_000))
        assertEquals("missed", invite.effectiveStatus(61_000))
        assertEquals("answered", invite.copy(status = "answered").effectiveStatus(61_000))
        assertEquals("declined", invite.copy(status = "declined").effectiveStatus(61_000))
    }

    @Test fun delayedServiceStartRequiresAnActiveUnclaimedBackgroundInvitation() {
        val invite = VoiceCallInviteDeadline(
            id = "call",
            conversationId = "conversation",
            initiatedAtMillis = 1_000,
            heartbeatCaller = HeartbeatVoiceCallCaller("assistant", "Assistant", "Hello"),
            notificationAnswerToken = "token",
        )

        assertTrue(invite.canPresentHeartbeatInBackground("call", null, foreground = false, now = 60_999))
        assertFalse(invite.canPresentHeartbeatInBackground("call", null, foreground = false, now = 61_000))
        assertFalse(invite.canPresentHeartbeatInBackground("call", null, foreground = true, now = 2_000))
        assertFalse(invite.canPresentHeartbeatInBackground("call", "call", foreground = false, now = 2_000))
        assertFalse(invite.canPresentHeartbeatInBackground("new-call", null, foreground = false, now = 2_000))
        assertFalse(invite.copy(status = "declined").canPresentHeartbeatInBackground("call", null, foreground = false, now = 2_000))
        assertFalse(invite.copy(notificationAnswerToken = null).canPresentHeartbeatInBackground("call", null, foreground = false, now = 2_000))
    }
}
