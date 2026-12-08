package me.rerere.rikkahub.personal.heartbeat

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatUserActivityTest {
    @Test fun toolOnlyAssistantReplyContributesToHeartbeatActivity() {
        val timestamp = LocalDateTime(2026, 12, 7, 8, 30)
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool("call-id", "request_voice_call", "{}")),
            createdAt = timestamp,
        )
        assertTrue(message.toText().isBlank())
        assertEquals(
            timestamp.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds(),
            heartbeatAssistantMessageAt(message),
        )
        assertNull(heartbeatAssistantMessageAt(message.copy(parts = emptyList())))
        assertNull(heartbeatAssistantMessageAt(message.copy(role = MessageRole.USER)))
    }
}
