package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.copyWithForkedFiles
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.voice.voiceCallSummaryPrompt
import me.rerere.rikkahub.data.voice.withStandaloneVoiceCallSummary
import org.junit.Assert.assertNull
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationStreamProjectionTest {
    private fun call(id: String): List<MessageNode> {
        val transcript = listOf(UIMessage.user("raw question"), UIMessage.assistant("raw reply"))
        val card = UIMessage.assistant("").copy(annotations = listOf(
            UIMessageAnnotation.VoiceCallRecord(
                callId = id, durationSeconds = 20, standalone = true, cardAnchor = true,
                messageIds = transcript.mapTo(mutableSetOf()) { it.id.toString() },
            ),
        ))
        return (transcript + card).map { MessageNode.of(it) }
    }

    @Test
    fun summarizedCallSurvivesStreamingRegenerationAndForkBeforeRollingArchive() {
        val old = List(1000) { MessageNode.of(UIMessage.user("history $it")) }
        val question = UIMessage.user("next")
        val prefix = old + call("first") + MessageNode.of(question)
        val base = Conversation.ofId(Uuid.random(), messages = prefix)
            .withStandaloneVoiceCallSummary("first", "Friday")!!
        val input = base.messagesForGeneration()
        assertEquals(old.size + 1, input.size)
        assertEquals(prefix.lastIndex, base.visibleMessageNodeIndexAt(input.lastIndex))
        assertNull(base.visibleMessageNodeIndexAt(input.size))
        val reply = UIMessage.assistant("answer")
        val opened = ConversationStreamProjection().publish(base, input + reply, 1)
        assertEquals(base.messageNodes + MessageNode.of(reply).copy(id = opened.messageNodes.last().id), opened.messageNodes)
        assertEquals(input + reply, base.updateCurrentMessages(input + reply).messagesForGeneration())
        val retry = UIMessage.assistant("retry")
        val target = opened.messageNodes.lastIndex
        val regenerated = ConversationStreamProjection().publish(
            opened, opened.messagesForGeneration(0 until target) + retry, 2,
        )
        assertEquals(base.messageNodes, regenerated.messageNodes.take(target))
        assertEquals(listOf(reply, retry), regenerated.messageNodes.last().messages)
        assertEquals(retry, regenerated.messageNodes.last().currentMessage)
        val forkNodes = regenerated.messageNodes.takeWhile { it.currentMessage.id != retry.id } + regenerated.messageNodes.last()
        val fork = regenerated.copy(messageNodes = forkNodes.map { node ->
            node.copy(id = Uuid.random(), messages = node.messages.map { it.copyWithForkedFiles { url -> url } })
        })
        assertEquals(input + retry, fork.messagesForGeneration())
        val selection = fork.selectCompressionHistory(2, true)
        assertEquals(old.size + 3, selection.nodes.size)
        assertEquals(old.map { it.currentMessage.parts } + listOf(listOf(UIMessagePart.Text("[语音通话摘要] Friday"))),
            selection.messages.map { it.parts })
        val archived = fork.withCompressionResultIfBaseUnchanged(
            null, emptySet(), "rolled", selection.nodes.mapTo(mutableSetOf()) { it.id }, null,
            selection.nodes.associate { it.id to it.currentMessage },
        )!!
        assertNull(archived.voiceCallSummaryPrompt())
        assertEquals(listOf(question, retry), archived.messagesForGeneration())
        assertEquals(fork.messageNodes, archived.messageNodes)
        assertEquals(selection.messages, archived.copy(compressedSummary = null).selectCompressionHistory(2, false).messages)
    }

    @Test
    fun onlyCallsBeforeTheRetainedTurnAreAbsorbedInOrder() {
        val before = MessageNode.of(UIMessage.user("before"))
        val after = MessageNode.of(UIMessage.user("after"))
        val keep = MessageNode.of(UIMessage.user("keep"))
        val base = Conversation.ofId(Uuid.random(), messages = listOf(before) + call("a") + after + keep + call("b"))
            .withStandaloneVoiceCallSummary("a", "first")!!.withStandaloneVoiceCallSummary("b", "second")!!
        for (events in listOf("- 进度：已完成", "进度：已完成\n复核：周五", "- 进度：已完成\n- 复核：周五")) {
            val updated = base.withStandaloneVoiceCallSummary("a", events)!!
            val messages = updated.selectCompressionHistory(1, true).messages
            assertEquals(listOf("before", "[语音通话摘要]\n$events", "after"), messages.map { it.toText() })
        }
        val selection = base.selectCompressionHistory(1, true)
        assertEquals(listOf("before", "[语音通话摘要] first", "after"), selection.messages.map { it.toText() })
        val ids = selection.nodes.mapTo(mutableSetOf()) { it.id }
        val expected = selection.nodes.associate { it.id to it.currentMessage }
        assertNull(base.withStandaloneVoiceCallSummary("a", "changed")!!.withCompressionResultIfBaseUnchanged(
            null, emptySet(), "rolled", ids, null, expected,
        ))
        val saved = base.withCompressionResultIfBaseUnchanged(null, emptySet(), "rolled", ids, null, expected)!!
        assertEquals(listOf(keep.currentMessage), saved.messagesForGeneration())
        assertEquals("Call 1: second", saved.voiceCallSummaryPrompt()!!.lines().last())
        assertEquals(saved.messageNodes.takeLast(4), saved.visibleMessageNodes)
    }

    @Test
    fun changedPositionsUseIdentityAndNeverReplaceHiddenNodes() {
        val question = UIMessage.user("question")
        val reply = UIMessage.assistant("answer")
        val projection = ConversationStreamProjection()
        val base = Conversation.ofId(Uuid.random(), messages = listOf(MessageNode.of(question)))
        val opened = projection.publish(base, listOf(question, reply), 1)
        val shifted = opened.copy(messageNodes = call("a") + opened.messageNodes)
            .withStandaloneVoiceCallSummary("a", "summary")!!
        val updated = reply.copy(parts = listOf(UIMessagePart.Text("final")))
        val saved = projection.publish(shifted, listOf(updated), 2, force = true)
        assertEquals(shifted.messageNodes.dropLast(1), saved.messageNodes.dropLast(1))
        assertEquals(listOf(question, updated), saved.messagesForGeneration())
        for (hidden in shifted.messageNodes.take(3)) {
            val collision = updated.copy(id = hidden.currentMessage.id)
            val stream = ConversationStreamProjection()
            val appended = stream.publish(shifted, listOf(question, collision), 3)
            assertEquals(shifted.messageNodes, appended.messageNodes.dropLast(1))
            val local = appended.messageNodes.last().currentMessage
            org.junit.Assert.assertNotEquals(collision.id, local.id)
            assertEquals(collision.copy(id = local.id), appended.messagesForGeneration().last())
            val finished = collision.copy(parts = listOf(UIMessagePart.Text("done")))
            val flushed = stream.publish(appended.copy(), listOf(question, finished), 4, force = true)
            assertEquals(shifted.messageNodes, flushed.messageNodes.dropLast(1))
            assertEquals(finished.copy(id = local.id), flushed.messagesForGeneration().last())
        }
    }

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
