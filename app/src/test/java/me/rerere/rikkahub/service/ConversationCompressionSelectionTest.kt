package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.mcp.standaloneMcpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskRecord
import me.rerere.rikkahub.data.mcp.snapshotMcpTaskForFork
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskReplySource
import me.rerere.rikkahub.data.mcp.mcpTaskSummaryPrompt
import me.rerere.rikkahub.data.mcp.withMcpTaskRecord
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationCompressionSelectionTest {
    private val task = McpTaskRecord("id", "server", "demo", active = false, startedAtMs = 1, rollingNotes = listOf("进度"))
    private val start = Conversation(
        assistantId = Uuid.random(), messageNodes = listOf(UIMessage.user("old").toMessageNode()),
    ).withMcpTaskRecord(task)
    private val base = start.copy(messageNodes = start.messageNodes + UIMessage.user("new").toMessageNode())
    private val card = start.messageNodes.last().id

    @Test
    fun firstWriteWaitsOutsideLockAndRechecksOwnershipBeforeMerging() = runBlocking {
        val original = start.copy(messageNodes = start.messageNodes.take(1))
        val scope = CoroutineScope(SupervisorJob())
        val session = ConversationSession(original.id, original, scope) {}
        val generating = CompletableDeferred<Unit>()
        session.setJob(generating)
        var saves = 0
        var allowed = true
        suspend fun save() = session.writeTaskRecord(
            original.assistantId, "id", { allowed },
            { old, _ -> task.copy(active = true, inferenceCount = (old?.inferenceCount ?: 0) + 1) },
            exists = { true }, load = { original }, persist = { saves++ },
        )
        try {
            val pending = async(start = CoroutineStart.UNDISPATCHED) { save() }
            assertFalse(pending.isCompleted)
            assertEquals(0, saves)
            session.withPersistence {
                session.updateState { it.copy(messageNodes = it.messageNodes + UIMessage.assistant("reply").toMessageNode()) }
            }
            generating.complete(Unit)
            assertEquals(1, pending.await()?.record?.inferenceCount)
            assertEquals(2, save()?.record?.inferenceCount)
            assertEquals("reply", session.state.value.currentMessages.last().toText())
            assertEquals(3, session.state.value.messageNodes.size)
            assertEquals(2, session.state.value.standaloneMcpTaskRecord("id")?.inferenceCount)
            allowed = false
            assertNull(save())
            assertEquals(2, saves)
        } finally {
            generating.cancel()
            scope.cancel()
        }
    }

    private fun Conversation.commit(selection: ConversationCompressionSelection) =
        withCompressionResultIfBaseUnchanged(
            expectedSummary = null, expectedCompressedNodeIds = emptySet(), newSummary = "已合并",
            nodeIdsToCompress = selection.nodes.mapTo(mutableSetOf()) { it.id },
            newAutoCompressConfig = null, expectedMessages = selection.nodes.associate { it.id to it.currentMessage },
        )

    @Test
    fun rollingAndRecoveryCompressionNeverReadTheOriginalPollingReplies() {
        val replies = List(10) {
            UIMessage.assistant("发言原文$it").copy(
                annotations = listOf(McpTaskReplySource(task.taskId, task.serverName)),
            ).toMessageNode()
        }
        val history = base.copy(messageNodes = start.messageNodes + replies + base.messageNodes.last())
        val selection = history.selectCompressionHistory(1, true)
        assertEquals(listOf("old", "[后台任务摘要]\n- 进度"), selection.messages.map { it.toText() })
        assertEquals(start.messageNodes, selection.nodes)
        val saved = requireNotNull(history.commit(selection))
        assertEquals(history.messageNodes, saved.messageNodes)
        val legacy = history.copy(compressedMessageNodeIds = history.messageNodes.dropLast(1).mapTo(mutableSetOf()) { it.id })
        assertTrue(legacy.selectCompressionHistory(1, false).messages.isEmpty())
        val withoutNotes = history.withMcpTaskRecord(task.copy(rollingNotes = emptyList()))
        assertTrue("10 条消息" in withoutNotes.selectCompressionHistory(1, true).messages.last().toText())
    }

    @Test
    fun archiveOnlyAfterSuccessfulMergeAndNeverProjectTheDetails() {
        val selection = base.selectCompressionHistory(1, true)
        val projected = selection.messages.last()
        assertTrue(projected.toText().contains("[后台任务摘要]"))
        assertTrue(projected.toText().contains("进度"))
        assertTrue(projected.annotations.isEmpty())
        assertTrue(base.mcpTaskSummaryPrompt()!!.contains("进度"))
        val archived = checkNotNull(base.commit(selection))
        assertTrue(card in archived.activeCompressedMessageNodeIds)
        assertNull(archived.mcpTaskSummaryPrompt())
        assertTrue(archived.selectCompressionHistory(1, true).messages.isEmpty())
        val changed = base.withMcpTaskRecord(task.copy(summary = "- 测试：已结束"))
        assertNull(changed.commit(selection))
        val text = changed.selectCompressionHistory(1, true).messages.last().toText()
        assertTrue("- 测试：已结束" in text)
        assertFalse("进度" in text)
    }

    @Test
    fun oldProcessAndLegacyActiveCardsCanBeArchivedOnRestore() {
        val live = base.withMcpTaskRecord(task.copy(active = true))
        val source = live.messageNodes.single { it.id == card }.currentMessage
        val running = checkNotNull(source.mcpTaskRecord())
        assertTrue(running.active)
        assertNotNull(running.pollingProcessId)
        for (owner in listOf(null, "previous-process")) {
            val stale = source.copy(annotations = listOf(running.copy(pollingProcessId = owner)))
            val restored = live.copy(messageNodes = live.messageNodes.map {
                if (it.id == card) it.copy(messages = listOf(stale)) else it
            })
            val ended = checkNotNull(restored.standaloneMcpTaskRecord(task.taskId))
            assertFalse(ended.active)
            assertEquals(task.startedAtMs, ended.endedAtMs)
            val selection = restored.selectCompressionHistory(1, true)
            assertTrue(selection.nodes.any { it.id == card })
            assertNull(checkNotNull(restored.commit(selection)).mcpTaskSummaryPrompt())
        }
    }

    @Test
    fun truncatedUserRegenerationCannotCompressLaterProgressIntoThePrompt() {
        val point = base.messageNodes.last().currentMessage
        val history = base.copy(messageNodes = base.messageNodes + UIMessage.assistant("later").toMessageNode())
        val late = history.withMcpTaskRecord(task.copy(endedAtMs = Long.MAX_VALUE)).truncateAtUser(point.id)
        val selection = late.selectCompressionHistory(1, true, taskCutoff = point)
        assertEquals(listOf("old"), selection.messages.map { it.toText() })
        assertFalse(selection.nodes.any { it.id == card })
        val saved = checkNotNull(late.commit(selection))
        assertNull(saved.mcpTaskSummaryPrompt(taskCutoff = point))
        assertNotNull(saved.standaloneMcpTaskRecord(task.taskId))
        val earlier = late.withMcpTaskRecord(task.copy(endedAtMs = 2))
        assertTrue(earlier.selectCompressionHistory(1, true, point).nodes.any { it.id == card })
    }

    @Test
    fun historicalForkAndRegenerationCannotUseLaterTaskUpdates() {
        val point = base.messageNodes.last()
        val history = base.copy(messageNodes = base.messageNodes + UIMessage.assistant("later").toMessageNode())
        for (record in listOf(task, task.copy(active = true), task.copy(endedAtMs = Long.MAX_VALUE))) {
            val updated = history.withMcpTaskRecord(record)
            assertFalse(updated.forkPrefix(point.currentMessage.id).any { it.id == card })
            assertNull(updated.mcpTaskSummaryPrompt(0..2))
        }
        val earlier = history.withMcpTaskRecord(task.copy(endedAtMs = 2))
        assertTrue(earlier.forkPrefix(point.currentMessage.id).any { it.id == card })
        assertTrue("进度" in checkNotNull(earlier.mcpTaskSummaryPrompt(0..2)))
    }

    @Test
    fun forkKeepsClosedProgressAndLeavesRoomForNewTicks() {
        val live = base.withMcpTaskRecord(task.copy(active = true))
        val fork = live.copy(id = Uuid.random(), messageNodes = live.messageNodes.map { node ->
            node.copy(messages = node.messages.map { it.snapshotMcpTaskForFork() })
        })
        val snapshot = checkNotNull(fork.messageNodes.single { it.id == card }.currentMessage.mcpTaskRecord())
        assertTrue(checkNotNull(live.standaloneMcpTaskRecord(task.taskId)).active)
        assertNotEquals(task.taskId, snapshot.taskId)
        assertFalse(snapshot.active)
        assertEquals(task.rollingNotes, snapshot.rollingNotes)
        assertTrue(fork.selectCompressionHistory(1, true).nodes.any { it.id == card })
        val updated = fork.withMcpTaskRecord(task.copy(active = true))
        assertTrue(checkNotNull(updated.standaloneMcpTaskRecord(task.taskId)).active)
        assertEquals(snapshot, updated.standaloneMcpTaskRecord(snapshot.taskId))
    }

    @Test
    fun activeOrRetainedCardsStayAvailableForFurtherUpdates() {
        val active = base.withMcpTaskRecord(task.copy(active = true))
        val selection = active.selectCompressionHistory(1, true)
        assertTrue(selection.nodes.none { it.id == card })
        val after = checkNotNull(active.commit(selection))
        assertTrue(after.mcpTaskSummaryPrompt()!!.contains("进度"))
        val ended = after.withMcpTaskRecord(task)
        assertEquals(card, ended.selectCompressionHistory(1, true).nodes.single().id)
        assertTrue(start.selectCompressionHistory(1, true).nodes.isEmpty())
    }
}
