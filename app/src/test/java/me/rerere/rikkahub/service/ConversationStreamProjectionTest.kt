package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationStreamProjectionTest {
    @Test
    fun continuationKeepsToolCallAndResultWhenBothUpdatesWereThrottled() {
        val archived = MessageNode.of(UIMessage.user("older context"))
        val question = UIMessage.user("Post a Moment")
        val conversation = Conversation.ofId(
            id = Uuid.random(),
            messages = listOf(archived, MessageNode.of(question)),
        ).copy(compressedSummary = "summary", compressedMessageNodeIds = setOf(archived.id))
        val projection = ConversationStreamProjection()
        val toolStep = UIMessage.assistant("")
        val call = UIMessagePart.Tool(toolCallId = "moment-1", toolName = "post_moment", input = "{}")
        val opening = projection.publish(conversation, listOf(question, toolStep), nowNanos = 1)
        val requested = toolStep.copy(parts = listOf(call))
        val completed = toolStep.copy(parts = listOf(call.copy(output = listOf(UIMessagePart.Text("saved")))))

        assertSame(opening, projection.publish(opening, listOf(question, requested), nowNanos = 10))
        assertSame(opening, projection.publish(opening, listOf(question, completed), nowNanos = 20))

        val reply = UIMessage.assistant("Posted")
        val updated = projection.publish(opening, listOf(question, completed, reply), nowNanos = 100_000_000)

        assertEquals(listOf(question, completed, reply), updated.visibleMessageNodes.map { it.currentMessage })
        assertSame(archived, updated.messageNodes.first())
        assertEquals(call.toolCallId, updated.currentMessages[2].getTools().single().toolCallId)
        assertEquals(listOf(UIMessagePart.Text("saved")), updated.currentMessages[2].getTools().single().output)
    }

    @Test
    fun completionFlushesTheLastThrottledUpdate() {
        val projection = ConversationStreamProjection()
        val conversation = Conversation.ofId(Uuid.random())
        val first = UIMessage.assistant("First")
        val opening = projection.publish(conversation, listOf(first), nowNanos = 1)
        val completed = first.copy(parts = listOf(UIMessagePart.Text("First and last")))

        assertSame(opening, projection.publish(opening, listOf(completed), nowNanos = 2))
        val updated = projection.publish(opening, listOf(completed), nowNanos = 3, force = true)

        assertEquals(listOf(completed), updated.currentMessages)
    }
}
