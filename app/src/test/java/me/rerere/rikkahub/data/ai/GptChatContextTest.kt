package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.projectMessageQuotes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GptChatContextTest {
    @Test fun rulesMoveWithoutRewritingEarlierUserMessagesOrToolHistory() {
        val history = List(8) { UIMessage.user("turn $it") }
        val tool = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Tool("id", "lookup", "{}", listOf(UIMessagePart.Text("result"))),
        ))
        val turns = listOf(history, history + tool, history + tool + UIMessage.user("more"))
        turns.forEachIndexed { index, messages ->
            val request = projectMessageQuotes(messages, injectProtocol = true, useGptChatPrefix = true)
                .withChatRequestContext(null, "state $index", null, "translate", true)
            assertEquals(messages, request.filterNot { it.role == MessageRole.SYSTEM })
            assertTrue(request.drop(messages.size).all { it.role == MessageRole.SYSTEM })
            assertEquals(1, request.count { "message_quote" in it.toText() })
            assertEquals("state $index\n\ntranslate", request.last().toText())
        }
    }

    @Test fun userDataRemainsUserContentAndTheOriginalHistoryIsUnmodified() {
        val original = listOf(UIMessage.user("question"))
        val request = original.withChatRequestContext("timeline", "state", "audio", "translate", true)
        assertEquals(MessageRole.USER, request.first().role)
        assertEquals(UIMessagePart.Text("timeline"), request.first().parts.last())
        assertFalse("timeline" in request.last().toText())
        assertEquals("state\n\naudio\n\ntranslate", request.last().toText())
        assertEquals("question", original.single().toText())
        assertEquals(original.withRuntimeUserContext("timeline\n\naudio\n\ntranslate").withRuntimeContextInstruction("state")
            .map { it.parts }, original.withChatRequestContext("timeline", "state", "audio", "translate", false).map { it.parts })
    }
}
