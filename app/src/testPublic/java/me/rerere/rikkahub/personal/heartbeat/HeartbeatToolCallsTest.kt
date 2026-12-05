package me.rerere.rikkahub.personal.heartbeat

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatToolCallsTest {
    @Test
    fun deliveredReplyRestoresTextResultsWithoutReplayableToolParts() {
        val post = tool("post_moment")
        val clock = tool("get_time_info")
        val pending = tool("search_web").copy(output = emptyList())
        val toolTurn = UIMessage.assistant("").copy(parts = listOf(post, pending, tool(SentinelRun.NAME)))
        val nextTurn = UIMessage.assistant("").copy(parts = listOf(clock))
        val reply = UIMessage.assistant("Done")
        val delivered = reply.heartbeatDeliveryMessage(
            text = "Done",
            voiceReply = null,
            sentinelEvidence = emptyList(),
            toolCalls = heartbeatToolCalls(listOf(toolTurn, nextTurn, reply)),
        )

        val restored = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(delivered))
        val cards = restored.annotations.filterIsInstance<UIMessageAnnotation.HeartbeatToolCalls>().single()
        assertEquals(listOf(post, clock), cards.calls)
        assertEquals("Done", restored.toText())
        assertTrue(restored.getTools().isEmpty())
    }

    @Test
    fun noTextReceiptIsOmitted() {
        val imageOnly = tool("image_tool").copy(output = listOf(UIMessagePart.Image("file:///image")))
        assertNull(heartbeatToolCalls(listOf(UIMessage.assistant("").copy(parts = listOf(imageOnly)))))
    }

    private fun tool(name: String) = UIMessagePart.Tool(
        toolCallId = name,
        toolName = name,
        input = "{}",
        output = listOf(UIMessagePart.Text("result")),
    )
}
