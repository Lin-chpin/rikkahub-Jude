package me.rerere.rikkahub.data.repository

import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskReplySource
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeMetaRow
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.mcp.mcpTaskReplyCounts
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class InferenceHistoryTest {
    private val owner = Uuid.random()
    private val task = McpTaskRecord("task", "server", "test", startedAtMs = 1, active = false)
    private val card = UIMessage.assistant("").copy(annotations = listOf(task))
    private val answer = UIMessage.assistant("reply")
    private val user = UIMessage.user("pending")

    @Test fun sparseSqlSlotsAreNotArchiveGaps() = runBlocking {
        val nodes = listOf(user, answer, card).map { it.toMessageNode() }
        val rows = nodes.zip(listOf(0, 3, 7)) { node, slot -> MessageNodeMetaRow(node.id.toString(), slot) }
        val archived = setOf(nodes.first().id)
        val visible = checkNotNull(visibleHistory(rows, archived))
        assertEquals(listOf(3, 7), visible.rows.map { it.nodeIndex })
        assertEquals(listOf(1, 2), visible.positions)
        assertNull(hiddenLastTurn(nodes.drop(1), visible.positions, rows.size) { error("unexpected archive read") })
        assertNull(visibleHistory(rows + rows.last(), archived))
        assertNull(visibleHistory(rows.reversed(), archived))
    }

    @Test fun metadataSelectionDoesNotRequireAnyArchivedBody() {
        val ids = List(6078) { Uuid.random() }
        val rows = ids.mapIndexed { i, id -> MessageNodeMetaRow(id.toString(), i) }
        val archived = ids.take(5513).toSet()
        val history = checkNotNull(visibleHistory(rows, archived))
        assertEquals(rows.drop(5513), history.rows)
        assertNull(visibleHistory(rows, archived + Uuid.random()))
        assertNull(visibleHistory(rows.drop(1), archived))
        assertTrue(checkNotNull(visibleHistory(rows, ids.toSet())).rows.isEmpty())
    }

    @Test fun interleavedArchivePreservesCountsAndGenerationInput() {
        val reply = answer.copy(annotations = listOf(McpTaskReplySource("task", "test")))
        val nodes = listOf(reply, user, reply, answer).map { it.toMessageNode() }
        val archived = setOf(nodes[0].id, nodes[2].id)
        val full = Conversation(assistantId = owner, messageNodes = nodes,
            compressedSummary = "summary", compressedMessageNodeIds = archived)
        val rows = nodes.mapIndexed { index, node ->
            MessageNodeMetaRow(node.id.toString(), index, "task".takeIf { index % 2 == 0 })
        }
        val visible = checkNotNull(visibleHistory(rows, archived))
        val partial = full.copy(messageNodes = visible.rows.map { nodes[it.nodeIndex] },
            hasUnloadedCompressedNodes = true, unloadedCompressedNodeCount = 2,
            unloadedReplyPositions = visible.archivedReplies)
        assertEquals(full.messagesForGeneration(), partial.messagesForGeneration())
        assertEquals(full.mcpTaskReplyCounts(), partial.mcpTaskReplyCounts())
        assertEquals(full.mcpTaskReplyCounts(0..1), partial.mcpTaskReplyCounts(0..0))
        assertEquals(4, partial.storedNodeIndex(2))
    }

    @Test fun visibleSuffixAvoidsTailReadAndHiddenUserStillBlocksDelivery() = runBlocking {
        val nodes = listOf(answer.toMessageNode(), card.toMessageNode())
        assertNull(hiddenLastTurn(nodes, listOf(200, 201), 202) { error("unexpected read") })
        val hidden = hiddenLastTurn(nodes, listOf(200, 202), 203) { user }
        val partial = Conversation(assistantId = owner, messageNodes = nodes,
            hasUnloadedCompressedNodes = true, unloadedTailPosition = nodes.size, unloadedLastTurn = hidden)
        assertFalse(partial.lastMessageForDelivery().allowsPollingReply())
        val next = partial.copy(messageNodes = nodes + answer.toMessageNode())
        assertTrue(next.lastMessageForDelivery().allowsPollingReply())
    }

    @Test fun guardReadsOnlyTaskAndTailAndRechecksSelectedVersion() = runBlocking {
        fun row(index: Int, vararg messages: UIMessage) = MessageNodeEntity(
            Uuid.random().toString(), "window", index, JsonInstant.encodeToString(messages.toList()), messages.lastIndex)
        val ledger = row(6077, card)
        var last = row(6076, answer, user)
        var reads = 0
        val dao = Proxy.newProxyInstance(MessageNodeDAO::class.java.classLoader, arrayOf(MessageNodeDAO::class.java)) { _, method, args ->
            reads++
            assertEquals("window", args[0])
            when (method.name) {
                "taskNode" -> ledger.takeIf { args[1] == task.taskId }
                "latestNodes" -> if (args[2] == 0) listOf(ledger) else listOf(last)
                else -> error("Unexpected read: ${method.name}")
            }
        } as MessageNodeDAO
        val first = dao.readPollingState("window", owner, task.taskId)
        assertEquals(owner, first.assistantId)
        assertEquals(task, first.record)
        assertFalse(first.canReceive)
        last = last.copy(selectIndex = 0)
        val next = dao.readPollingState("window", owner, "different")
        assertTrue(next.canReceive)
        assertNull(next.record)
        assertEquals(6, reads)
    }
}
