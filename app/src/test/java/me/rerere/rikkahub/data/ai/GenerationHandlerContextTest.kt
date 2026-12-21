package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationHandlerContextTest {
    @Test
    fun localSentinelImagesAreRemovedBeforeOcrAndProviderProjectionOnly() {
        val capture = UIMessagePart.Image("file:///files/sentinel_captures/sentinel-1.jpg")
        val legacy = UIMessagePart.Image("file:///files/images/sentinel-2.jpg")
        val photo = UIMessagePart.Image("file:///files/images/photo.jpg")
        val remote = UIMessagePart.Image("https://example.org/images/sentinel-3.jpg")
        val first = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(capture, photo, remote))
        val tool = UIMessagePart.Tool("id", "example", "{}", output = listOf(legacy))
        val tail = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))
        val projected = generationStepContextMessages(listOf(first), 1, listOf(first, tail))
        assertEquals(listOf(photo, remote), projected.first().parts.filterIsInstance<UIMessagePart.Image>())
        val projectedTool = projected.last().parts.single() as UIMessagePart.Tool
        assertTrue(projectedTool.isExecuted)
        assertTrue(projectedTool.output.none { it is UIMessagePart.Image })
        assertSame(capture, first.parts.first())
        assertSame(legacy, tool.output.single())
    }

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

    @Test
    fun `normal chat removes historical sentinel protocol without changing stored messages`() {
        val sentinelCall = UIMessagePart.ToolCall("legacy-call", "sentinel_observe", "{}")
        val sentinelResult = UIMessagePart.ToolResult(
            toolCallId = "legacy-call",
            toolName = "sentinel_observe",
            content = JsonPrimitive("observed"),
            arguments = JsonObject(emptyMap()),
        )
        val textWithLegacyCall = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("旧回复"), sentinelCall),
        )
        val response = UIMessage(role = MessageRole.TOOL, parts = listOf(sentinelResult))
        val modernCall = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "modern-call",
                    toolName = "sentinel_observe",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("observed")),
                ),
            ),
        )
        val messages = listOf(UIMessage.user("继续"), textWithLegacyCall, response, modernCall)

        val context = messages.withoutUnavailableHeartbeatSentinelHistory(
            availableToolNames = emptySet(),
            requestSource = "Normal",
        )

        assertEquals(2, context.size)
        assertEquals(listOf(UIMessagePart.Text("旧回复")), context.last().parts)
        assertTrue(messages[1].parts.contains(sentinelCall))
        assertEquals(listOf(sentinelResult), messages[2].parts)
        assertEquals(listOf(modernCall.parts.single()), messages.last().parts)
    }

    @Test
    fun `normal chat preserves the current failed sentinel result while stripping older history`() {
        val oldCall = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool("old", "sentinel_observe", "{}")),
        )
        val currentFailure = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    "current",
                    "sentinel_observe",
                    "{}",
                    listOf(UIMessagePart.Text("tool unavailable; answer naturally")),
                ),
            ),
        )
        val messages = listOf(oldCall, UIMessage.user("现在几点？"), currentFailure)

        val context = messages.withoutUnavailableHeartbeatSentinelHistory(
            availableToolNames = emptySet(),
            requestSource = "Normal",
            preserveTailFromIndex = 2,
        )

        assertEquals(listOf(messages[1], currentFailure), context)
    }

    @Test
    fun `heartbeat sentinel protocol remains untouched when sentinel is declared`() {
        val heartbeatCall = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool("sentinel", "sentinel_observe", "{}")),
        )
        val messages = listOf(heartbeatCall)

        assertSame(
            messages,
            messages.withoutUnavailableHeartbeatSentinelHistory(
                availableToolNames = setOf("sentinel_observe"),
                requestSource = "Heartbeat",
            ),
        )
        assertSame(
            messages,
            messages.withoutUnavailableHeartbeatSentinelHistory(
                availableToolNames = setOf("sentinel_observe"),
                requestSource = "Normal",
            ),
        )
    }

    @Test
    fun `unavailable sentinel tells normal chat to answer without retrying`() {
        val message = requireNotNull(unavailableHeartbeatSentinelMessage("Normal", "sentinel_observe"))

        assertTrue(message.contains("用户主动发起的正常聊天，不是后台心跳"))
        assertTrue(message.contains("在此模式不可用"))
        assertTrue(message.contains("不要模仿心跳汇报或再次尝试调用该工具"))
        assertNull(unavailableHeartbeatSentinelMessage("Heartbeat", "sentinel_observe"))
        assertNull(unavailableHeartbeatSentinelMessage("Normal", "search_web"))
    }
}
