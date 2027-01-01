package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.McpTaskStepKind
import me.rerere.ai.ui.McpTaskStepRecord
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskReplySource
import me.rerere.rikkahub.data.mcp.standaloneMcpTaskRecord
import me.rerere.rikkahub.data.mcp.withMcpTaskRecord
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class McpTaskDeliveryTest {
    private val task = McpTaskRecord("task", "server", "demo", startedAtMs = 1)
    private val before = UIMessage.assistant("before")
    private val reply = UIMessage.assistant("update").copy(
        annotations = listOf(McpTaskReplySource(task.taskId, "demo")),
    )
    private val base = Conversation(assistantId = Uuid.random(), messageNodes = listOf(before.toMessageNode()))

    private suspend fun ConversationSession.commit(
        allowed: () -> Boolean = { true },
        save: suspend (Conversation) -> Unit,
    ) = writeTaskRecord(
        base.assistantId, task.taskId, { true },
        transform = { old, safe ->
            (old ?: task).copy(
                totalTokens = 7,
                steps = listOf(McpTaskStepRecord("step", 2, McpTaskStepKind.TOOL, "send", "sent")),
                rollingNotes = if (safe) listOf("sent") else emptyList(),
            )
        },
        canDeliver = allowed, replyMessage = reply,
        exists = { true }, load = { state.value }, persist = save,
    )

    @Test fun oneSaveIncludesBothNodesAndFailureRollsBackBoth() = runBlocking {
        val session = ConversationSession(base.id, base, this) {}
        assertTrue(runCatching { session.commit { error("disk") } }.isFailure)
        assertEquals(base, session.state.value)
        val saves = mutableListOf<Conversation>()
        val result = requireNotNull(session.commit { saves += it })
        val saved = saves.single()
        assertEquals(listOf(before, reply), saved.currentMessages)
        assertTrue(result.replyDelivered)
        assertFalse(result.continuesReplyGroup)
        assertEquals(task.taskId, saved.standaloneMcpTaskRecord(task.taskId)?.taskId)
        assertEquals(McpTaskStepKind.TOOL, result.record.steps.single().kind)
    }

    @Test fun onlyConsecutiveRepliesToTheSameTaskUpdateSilently() = runBlocking {
        val ongoing = base.withMcpTaskRecord(task)
        suspend fun after(vararg messages: UIMessage, allowed: Boolean = true): McpTaskCommitResult {
            val chat = ongoing.copy(messageNodes = ongoing.messageNodes + messages.map { it.toMessageNode() })
            val session = ConversationSession(chat.id, chat, this@runBlocking) {}
            return requireNotNull(session.commit(allowed = { allowed }) {})
        }
        assertTrue(after(reply).continuesReplyGroup)
        assertFalse(after(reply, UIMessage.user("question"), UIMessage.assistant("answer")).continuesReplyGroup)
        assertFalse(after(reply, reply.copy(annotations = listOf(McpTaskReplySource("another", "demo")))).continuesReplyGroup)
        assertFalse(after(reply, allowed = false).continuesReplyGroup)
        val quiet = ongoing.copy(messageNodes = ongoing.messageNodes + reply.toMessageNode())
            .withMcpTaskRecord(task.copy(taskId = "other"))
        val active = ConversationSession(quiet.id, quiet, this) {}
        assertTrue(requireNotNull(active.commit {}).continuesReplyGroup)
        val gap = quiet.copy(hasUnloadedCompressedNodes = true, unloadedCompressedNodeCount = 1,
            unloadedGapsBefore = setOf(quiet.messageNodes.last().id))
        val interrupted = ConversationSession(gap.id, gap, this) {}
        assertFalse(requireNotNull(interrupted.commit {}).continuesReplyGroup)
    }

    @Test fun firstInsertWaitsForForegroundAndRechecksLiveState() = runBlocking {
        for (allowed in listOf(true, false)) {
            val session = ConversationSession(base.id, base, this) {}
            val job = CompletableDeferred<Unit>()
            session.setJob(job)
            var active = true
            val pending = async(start = CoroutineStart.UNDISPATCHED) { session.commit({ active }) {} }
            assertFalse(pending.isCompleted)
            val newer = UIMessage.assistant("finished")
            session.withPersistence {
                session.updateState { it.copy(messageNodes = it.messageNodes + newer.toMessageNode()) }
            }
            active = allowed
            job.complete(Unit)
            val saved = requireNotNull(pending.await())
            assertEquals(allowed, saved.replyDelivered)
            assertEquals(if (allowed) reply else newer, session.state.value.currentMessages.last())
            assertEquals(allowed, saved.record.rollingNotes.isNotEmpty())
        }
    }

    @Test fun pendingToolLiveCallAndReassignedConversationBlockDelivery() = runBlocking {
        val pending = before.copy(parts = listOf(UIMessagePart.Tool("call", "test", "{}")))
        val blocked = base.copy(messageNodes = listOf(pending.toMessageNode()))
        val session = ConversationSession(base.id, blocked, this) {}
        assertFalse(requireNotNull(session.commit {}).replyDelivered)
        session.replaceState(base)
        val callId = Uuid.random().toString()
        VoiceCallSessionRegistry.register(callId)
        try {
            assertFalse(requireNotNull(session.commit {}).replyDelivered)
        } finally {
            VoiceCallSessionRegistry.unregister(callId)
        }
        session.replaceState(base.copy(assistantId = Uuid.random()))
        assertNull(session.commit { fail("wrong owner") })
    }

    @Test fun userOrGenerationWinningTheRaceOnlyUpdatesLedger() = runBlocking {
        for (generating in listOf(true, false)) {
            val initial = base.withMcpTaskRecord(task)
            val session = ConversationSession(base.id, initial, this) {}
            val job = CompletableDeferred<Unit>()
            if (generating) session.setJob(job) else session.updateState {
                it.copy(messageNodes = it.messageNodes + UIMessage.user("new").toMessageNode())
            }
            val messages = session.state.value.currentMessages
            val saved = requireNotNull(session.commit { assertEquals(messages, it.currentMessages) })
            assertFalse(saved.replyDelivered)
            assertTrue(saved.record.rollingNotes.isEmpty())
            assertEquals(7L, saved.record.totalTokens)
            assertEquals(McpTaskStepKind.TOOL, saved.record.steps.single().kind)
            job.complete(Unit)
        }
    }
}
