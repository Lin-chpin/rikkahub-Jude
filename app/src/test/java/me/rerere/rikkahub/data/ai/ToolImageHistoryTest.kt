package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

class ToolImageHistoryTest {
    private fun tool(id: String) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "mcp__frame",
        input = "{}",
        output = listOf(UIMessagePart.Text("caption"), UIMessagePart.Image("file:///$id.png")),
    )

    private val last = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(tool("old"), UIMessagePart.Text("checking"), tool("a"), tool("b")),
    )
    private val messages = listOf(last.copy(parts = listOf(tool("first"))), UIMessage.user("next"), last)

    @Test
    fun previousTurnImagesAreAlreadyOmittedBeforeTheFirstToolAndStayOmitted() {
        val user = UIMessage.user("new turn").copy(parts = listOf(
            UIMessagePart.Text("new turn"), UIMessagePart.Image("file:///user.png"),
        ))
        val history = messages + user
        val step0 = history.projectToolImages(canSeeImages = true)
        val current = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool("c"), tool("d")))
        val step1 = (history + current).projectToolImages(canSeeImages = true)

        assertEquals(step0, step1.take(history.size))
        step0.flatMap { it.getTools() }.forEach {
            assertEquals(listOf(UIMessagePart.Text("caption"), UIMessagePart.Text("[工具返回图片已省略]")), it.output)
        }
        assertSame(user, step0.last())
        assertEquals(current, step1.last())
        assertEquals(tool("b"), last.getTools().last())
    }

    @Test
    fun relayDoesNotAppendHistoricalImagesWhenTheNewTurnStarts() {
        val history = messages + UIMessage.user("next turn")
        val result = history.projectToolImages(canSeeImages = true, relayAsText = true)
        assertEquals(history.size, result.size)
        assertSame(history.last(), result.last())
        assertFalse(result.flatMap { it.parts }.any { it is UIMessagePart.Image })
    }

    @Test
    fun historyWithoutUserKeepsLatestParallelGroup() {
        val result = listOf(messages.first(), last).projectToolImages(canSeeImages = true)
        assertEquals(UIMessagePart.Text("[工具返回图片已省略]"), result.first().getTools().single().output.last())
        assertEquals(last.getTools().drop(1), result.last().getTools().drop(1))
    }

    @Test
    fun onlyLatestParallelGroupKeepsImagesAndHistoryIsUnchanged() {
        val result = messages.projectToolImages(canSeeImages = true)
        val omitted = UIMessagePart.Text("[工具返回图片已省略]")
        assertEquals(omitted, result.first().getTools().single().output.last())
        assertEquals(omitted, result.last().getTools().first().output.last())
        assertEquals(last.getTools().drop(1), result.last().getTools().drop(1))
        assertSame(messages[1], result[1])
        assertEquals(tool("old"), last.getTools().first())
        assertEquals(tool("first"), messages.first().getTools().single())
    }

    @Test
    fun textOnlyModelKeepsCaptionsAndOmitsEvenCurrentImages() {
        val result = messages.projectToolImages(canSeeImages = false)
        assertEquals(4, result.flatMap { it.getTools() }.size)
        result.flatMap { it.getTools() }.forEach {
            assertEquals(listOf(UIMessagePart.Text("caption"), UIMessagePart.Text("[工具返回图片已省略]")), it.output)
        }
    }

    @Test
    fun relayGetsLatestImagesEvenWithNativeCallsFlattened() {
        val result = messages.projectToolImages(canSeeImages = true, relayAsText = true)
        assertFalse(result.any { it.getTools().isNotEmpty() })
        assertEquals(MessageRole.USER, result.last().role)
        assertEquals(listOf(tool("a").output.last(), tool("b").output.last()), result.last().parts)
    }
}
