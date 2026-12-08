package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

class GenerationHandlerContextTest {
    @Test
    fun `tool continuation appends results after an unchanged context window`() {
        val stablePrefix = listOf(
            UIMessage.user("older request"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("older answer"))),
            UIMessage.user("current request"),
        )
        val toolCall = UIMessagePart.Tool("call", "search_web", "{}")
        val firstStep = stablePrefix + UIMessage(role = MessageRole.ASSISTANT, parts = listOf(toolCall))
        val continuedStep = stablePrefix + UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(toolCall.copy(output = listOf(UIMessagePart.Text("result")))),
        )

        val firstContext = generationStepContextMessages(stablePrefix, stablePrefix.size, firstStep)
        val continuedContext = generationStepContextMessages(stablePrefix, stablePrefix.size, continuedStep)

        assertEquals(stablePrefix, firstContext.take(stablePrefix.size))
        assertEquals(stablePrefix, continuedContext.take(stablePrefix.size))
        assertEquals(toolCall, firstContext.last().parts.single())
        assertEquals("result", ((continuedContext.last().parts.single() as UIMessagePart.Tool).output.single() as UIMessagePart.Text).text)
    }

    @Test
    fun `resumed pending tool result remains in continuation tail`() {
        val stablePrefix = listOf(UIMessage.user("current request"))
        val pending = UIMessagePart.Tool("call", "search_web", "{}")
        val initialMessages = stablePrefix + UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pending))
        val completedMessages = stablePrefix + UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(pending.copy(output = listOf(UIMessagePart.Text("result")))),
        )

        val firstContext = generationStepContextMessages(stablePrefix, stablePrefix.size, initialMessages)
        val resumedContext = generationStepContextMessages(stablePrefix, stablePrefix.size, completedMessages)

        assertEquals(stablePrefix, firstContext.take(stablePrefix.size))
        assertEquals(stablePrefix, resumedContext.take(stablePrefix.size))
        assertEquals("result", ((resumedContext.last().parts.single() as UIMessagePart.Tool).output.single() as UIMessagePart.Text).text)
    }
}
