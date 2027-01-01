package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.copyWithForkedFiles
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.model.regenerationFollowsPollingReply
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
        assertEquals(emptyList<UIMessage>(), archived.copy(compressedSummary = null).selectCompressionHistory(2, false).messages)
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
    fun pollingHistorySurvivesAppendingRegenerationForkingAndToolFlush() {
        val question = UIMessage.user("question")
        val answer = UIMessage.assistant("answer")
        val start = listOf(MessageNode.of(question), MessageNode.of(answer))
        val replies = List(12) {
            MessageNode.of(UIMessage.assistant("poll $it").copy(
                annotations = listOf(UIMessageAnnotation.McpTaskReplySource("task", "server")),
            ))
        }
        val base = Conversation.ofId(Uuid.random(), messages = start + replies)
        val input = base.messagesForGeneration()
        assertEquals(listOf(question, answer), input)
        assertNull(base.visibleMessageNodeIndexAt(input.size))
        val initial = UIMessage.assistant("new")
        val projection = ConversationStreamProjection()
        val opened = projection.publish(base, input + initial, 1)
        assertEquals(base.messageNodes, opened.messageNodes.dropLast(1))
        assertEquals(base.messageNodes, base.updateCurrentMessages(input + initial).messageNodes.dropLast(1))
        val tool = UIMessagePart.Tool(toolCallId = "t", toolName = "lookup", input = "{}",
            output = listOf(UIMessagePart.Text("result")))
        val finished = initial.copy(parts = listOf(tool))
        val next = UIMessage.assistant("after tool")
        val flushed = projection.publish(opened, input + finished + next, 2, force = true)
        assertEquals(base.messageNodes, flushed.messageNodes.dropLast(2))
        assertEquals(input + finished + next, flushed.messagesForGeneration())
        val range = 0 until base.messageNodes.size
        val retry = UIMessage.assistant("retry")
        assertEquals(true, flushed.regenerationFollowsPollingReply(range, answer))
        assertEquals(false, flushed.regenerationFollowsPollingReply(null, answer))
        assertEquals(false, flushed.regenerationFollowsPollingReply(0 until flushed.messageNodes.lastIndex, finished))
        val regenerated = ConversationStreamProjection().publish(flushed, flushed.messagesForGeneration(range) + retry, 3)
        assertEquals(base.messageNodes, regenerated.messageNodes.take(base.messageNodes.size))
        assertEquals(listOf(finished, retry), regenerated.messageNodes[base.messageNodes.size].messages)
        assertEquals(next, regenerated.messageNodes.last().currentMessage)
        val fork = regenerated.copy(messageNodes = regenerated.messageNodes.dropLast(1).map { node ->
            node.copy(id = Uuid.random(), messages = node.messages.map { it.copyWithForkedFiles { url -> url } })
        })
        assertEquals(input + retry, fork.messagesForGeneration())
        assertEquals(replies.map { it.currentMessage }, fork.currentMessages.drop(2).dropLast(1))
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

    @Test
    fun stalledLongConversationPublishesOnlyTheLatestSnapshotAtTheOriginalDeadline() =
        withPendingFrame(List(1000) { UIMessage.user("history $it") }) {
            val latest = first.copy(parts = listOf(UIMessagePart.Text("First and second")))
            send(25_000_000L, first.copy(parts = listOf(UIMessagePart.Text("First and"))))
            send(49_000_000L, latest)
            assertEquals(history + first, session.state.value.currentMessages)
            assertEquals(listOf(first), published)
            assertEquals(listOf(40L), waits)

            expire(atNanos = 56_100_000L)

            assertEquals(history + latest, session.state.value.currentMessages)
            assertEquals(listOf(first, latest), published)

            val resumed = first.copy(parts = listOf(UIMessagePart.Text("First and second and third")))
            send(62_100_000L, resumed)
            assertEquals(listOf(40L, 44L), waits)
            assertEquals(history + latest, session.state.value.currentMessages)
            expire(atNanos = 106_100_000L)
            assertEquals(history + resumed, session.state.value.currentMessages)
            assertEquals(listOf(first, latest, resumed), published)
        }

    @Test
    fun forcedFlushInvalidatesThePendingFrame() = withPendingFrame {
        val completed = first.copy(parts = listOf(UIMessagePart.Text("Final")))
        session.updateGenerationState(owner) {
            projection.publish(it, listOf(completed), nowNanos = 20_000_000L, force = true)
        }
        expire()
        assertEquals(listOf(completed), session.state.value.currentMessages)
        assertEquals(listOf(first), published)
    }

    @Test
    fun nextMessageInvalidatesThePendingFrame() = withPendingFrame {
        val completed = first.copy(parts = listOf(UIMessagePart.Text("Final")))
        val next = UIMessage.assistant("Next")
        send(20_000_000L, completed, next)
        expire()
        assertEquals(listOf(completed, next), session.state.value.currentMessages)
        assertEquals(listOf(first, next), published)
    }

    @Test
    fun replacementGenerationCannotBeOverwrittenByThePreviousTimer() = withPendingFrame {
        val replacement = Job()
        session.setJob(replacement)
        val retry = UIMessage.assistant("Retry")
        ConversationStreamProjection().publishStreaming(scope, session, replacement, listOf(retry))
        val replaced = session.state.value
        assertEquals(listOf(retry), replaced.currentMessages)
        expire()
        assertSame(replaced, session.state.value)
        assertEquals(listOf(first), published)
    }

    @Test
    fun cancelledGenerationCannotPublishItsPendingFrame() = withPendingFrame {
        // During cancellation cleanup, the session still points at the inactive generation.
        val finish = CompletableDeferred<Unit>()
        CoroutineScope(scope.coroutineContext + owner).launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { finish.await() }
        }
        try {
            owner.cancel()
            expire()
            assertSame(owner, session.getJob())
            assertEquals(listOf(first), session.state.value.currentMessages)
            assertEquals(listOf(first), published)
        } finally {
            finish.complete(Unit)
            owner.join()
        }
    }

    private fun withPendingFrame(
        history: List<UIMessage> = emptyList(),
        test: suspend Stream.() -> Unit,
    ) = runBlocking {
        val stream = Stream(this, history)
        try {
            stream.send(0L, stream.first)
            stream.send(10_100_000L, stream.first.copy(parts = listOf(UIMessagePart.Text("First a"))))
            assertEquals(listOf(40L), stream.waits)
            stream.test()
        } finally {
            stream.session.cleanup()
        }
    }

    private class Stream(val scope: CoroutineScope, val history: List<UIMessage>) {
        val first = UIMessage.assistant("First")
        val owner = Job()
        val session = Conversation.ofId(Uuid.random(), messages = history.map { MessageNode.of(it) }).let { base ->
            ConversationSession(base.id, base, scope) {}.apply {
                replaceState(base)
                setJob(owner)
            }
        }
        val published = mutableListOf<UIMessage>()
        val waits = mutableListOf<Long>()
        private var nowNanos = 0L
        private var deadline = CompletableDeferred<Unit>()
        val projection = ConversationStreamProjection(
            nanoTime = { nowNanos },
            waitMillis = { millis ->
                waits += millis
                deadline.await()
            },
        )

        suspend fun send(atNanos: Long, vararg replies: UIMessage) {
            nowNanos = atNanos
            projection.publishStreaming(scope, session, owner, history + replies) { published += it }
            yield()
        }

        suspend fun expire(atNanos: Long = 50_100_000L) {
            nowNanos = atNanos
            val due = deadline
            deadline = CompletableDeferred()
            due.complete(Unit)
            yield()
        }
    }
}
