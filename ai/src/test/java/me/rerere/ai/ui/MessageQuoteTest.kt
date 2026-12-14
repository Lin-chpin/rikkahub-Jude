package me.rerere.ai.ui

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class MessageQuoteTest {
    @Test
    fun oldMessagesAndQuotedMessagesRoundTrip() {
        val old = UIMessage.user("reply")
        val original = Json.encodeToString(old)
        assertNull(Json.decodeFromString<UIMessage>(original).quote)
        val message = old.copy(
            quote = MessageQuote(
                sourceConversationId = Uuid.random(),
                sourceNodeId = Uuid.random(),
                sourceMessageId = Uuid.random(),
                sourceRole = MessageRole.ASSISTANT,
                bodySnapshot = "完整内容",
                excerpt = "内容",
                sourceCreatedAt = old.createdAt.toString(),
            )
        )
        assertEquals(message, Json.decodeFromString<UIMessage>(Json.encodeToString(message)))
    }
}
