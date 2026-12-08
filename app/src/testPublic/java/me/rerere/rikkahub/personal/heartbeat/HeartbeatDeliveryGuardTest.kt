package me.rerere.rikkahub.personal.heartbeat

import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatDeliveryGuardTest {
    @Test fun realAssistantTailAllowsHeartbeatAfterAUserMessageWasDeleted() {
        val activityAtStart = HeartbeatRunActivity(startedAtMillis = 100, initialLastUserMessageAt = 110)

        assertNull(heartbeatConversationBlock(MessageRole.ASSISTANT, conversationBusy = false))
        assertFalse(activityAtStart.hasNewUserMessage(lastUserMessageAt = 110))
    }

    @Test fun realUserTailAndActiveSendPreventOverlappingHeartbeat() {
        assertEquals(
            HeartbeatDeliveryBlock.USER_REPLY_PENDING,
            heartbeatConversationBlock(MessageRole.USER, conversationBusy = false),
        )
        assertEquals(
            HeartbeatDeliveryBlock.CONVERSATION_BUSY,
            heartbeatConversationBlock(MessageRole.ASSISTANT, conversationBusy = true),
        )
    }

    @Test fun newUserActivityDuringGenerationInvalidatesDelivery() {
        val activityAtStart = HeartbeatRunActivity(startedAtMillis = 100, initialLastUserMessageAt = 90)
        assertTrue(activityAtStart.hasNewUserMessage(lastUserMessageAt = 101))
        assertFalse(activityAtStart.hasNewUserMessage(lastUserMessageAt = 100))
    }
}
