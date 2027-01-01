package me.rerere.rikkahub.ui.pages.chat

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskReplySource
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.mcp.withMcpTaskRecord
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.gapsFromStoredIndices
import me.rerere.rikkahub.ui.components.message.pollingTimeLabel
import me.rerere.rikkahub.ui.components.message.visiblePollingReplies
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class McpReplyGroupingTest {
    private fun reply(body: String, task: String = "cinema") = MessageNode.of(
        UIMessage.assistant(body).copy(annotations = listOf(McpTaskReplySource(task, "server"))),
    )

    @Test fun compactRowKeepsItsKeyAndOriginalSourcesAcrossUpdates() {
        val history = List(500) { reply("item $it") }
        val first = history.take(3).groupAssistantToolContinuations().single()
        val row = history.groupAssistantToolContinuations().single()
        assertTrue(row.pollingGroup)
        assertEquals(first.node.id, row.node.id)
        assertEquals(listOf("item 497", "item 498", "item 499"),
            row.sourceNodes.visiblePollingReplies(false).map { it.currentMessage.toText() })
        assertEquals(history, row.sourceNodes.visiblePollingReplies(true))
        assertEquals(0, listOf(row).indexOfChatNode(history[12].id))
        assertEquals(history, history.groupAssistantToolContinuations(groupPolling = false).map { it.node })
    }

    @Test fun userAssistantAndOtherTasksEachStartANewRun() {
        val user = MessageNode.of(UIMessage.user("question"))
        val assistant = MessageNode.of(UIMessage.assistant("answer"))
        val nodes = listOf(reply("1"), reply("2"), user, reply("3"), assistant,
            reply("4"), reply("5", "coding"), reply("6", "coding"), reply("7"))
        val rows = nodes.groupAssistantToolContinuations()
        assertEquals(listOf(2, 1, 1, 1, 1, 2, 1), rows.map { it.sourceNodes.size })
        assertEquals(nodes, rows.flatMap { it.sourceNodes })
        assertFalse(rows[1].pollingGroup)
        assertFalse(rows[3].pollingGroup)
    }

    @Test fun archivedOrdinaryTurnsSeparateRepliesEvenBeforeFullHistoryLoads() {
        val chat = listOf(MessageNode.of(UIMessage.user("question")), MessageNode.of(UIMessage.assistant("answer")))
        val history = listOf(reply("first")) + chat + listOf(reply("second"), reply("third"))
        val full = Conversation(
            assistantId = Uuid.random(), messageNodes = history, compressedMessageNodeIds = chat.map { it.id }.toSet(),
        )
        val visible = full.visibleMessageNodes
        val partial = full.copy(
            messageNodes = visible, hasUnloadedCompressedNodes = true, unloadedCompressedNodeCount = 2,
            unloadedGapsBefore = visible.gapsFromStoredIndices(listOf(0, 3, 4)),
        )
        for (conversation in listOf(full, partial)) {
            val rows = conversation.visibleMessageNodes.groupAssistantToolContinuations(
                gapsBefore = conversation.gapsBeforeVisibleNodes(false),
            )
            assertEquals(listOf(history.take(1), history.takeLast(2)), rows.map { it.sourceNodes })
        }
        val revealed = full.messageNodes.groupAssistantToolContinuations(gapsBefore = full.gapsBeforeVisibleNodes(true))
        assertEquals(listOf(1, 1, 1, 2), revealed.map { it.sourceNodes.size })
    }

    @Test fun hiddenLedgersCarryArchivedGapsForwardToTheNextVisibleReply() {
        val chat = listOf(MessageNode.of(UIMessage.user("question")), MessageNode.of(UIMessage.assistant("answer")))
        val before = listOf(reply("first"))
        val after = listOf(reply("second"), reply("third"))
        val withLedgers = Conversation(
            assistantId = Uuid.random(), messageNodes = before + chat, compressedMessageNodeIds = chat.map { it.id }.toSet(),
        ).withMcpTaskRecord(McpTaskRecord("quiet", "b", "B", startedAtMs = 1))
            .withMcpTaskRecord(McpTaskRecord("quiet2", "c", "C", startedAtMs = 2))
        val full = withLedgers.copy(messageNodes = withLedgers.messageNodes + after)
        val visible = full.visibleMessageNodes
        val partial = full.copy(
            messageNodes = visible, hasUnloadedCompressedNodes = true, unloadedCompressedNodeCount = 2,
            unloadedGapsBefore = visible.gapsFromStoredIndices(listOf(0, 3, 4, 5, 6)),
        )
        for (conversation in listOf(full, partial)) {
            val (nodes, gaps) = conversation.visibleMessageNodes.projectTaskRows(
                false, null, conversation.gapsBeforeVisibleNodes(false),
            )
            assertEquals(before + after, nodes)
            assertEquals(setOf(after.first().id), gaps)
            assertEquals(listOf(before, after), nodes.groupAssistantToolContinuations(gapsBefore = gaps).map { it.sourceNodes })
            assertEquals(visible, visible.chatTaskRows(selecting = true))
            assertEquals(visible.size - 1, visible.chatTaskRows(targetId = visible[1].id).size)
        }
    }

    @Test fun identicalTextQuotesTheActualSelectedVersionEvenInHiddenHistory() {
        val nodes = List(8) { reply("identical") }
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val row = nodes.groupAssistantToolContinuations().single()
        assertNull(row.buildQuote(conversation, null))
        val selected = nodes[1]
        val quote = requireNotNull(row.pollingQuote(conversation, selected) { "visible: $it" })
        assertEquals(selected.id, quote.sourceNodeId)
        assertEquals(selected.currentMessage.id, quote.sourceMessageId)
        assertEquals("visible: identical", quote.bodySnapshot)
        assertNull(row.pollingQuote(conversation, nodes.last().copy(id = Uuid.random())))
        assertNull(row.pollingQuote(conversation.copy(messageNodes = nodes - selected), selected))
        val newVersion = selected.copy(messages = selected.messages + UIMessage.assistant("replacement"), selectIndex = 1)
        assertNull(row.pollingQuote(conversation.copy(messageNodes = listOf(newVersion)), selected))
    }

    @Test fun timesUseTheStoredLocalMinuteAndDistinguishMidnight() {
        val latest = LocalDateTime(2027, 1, 1, 0, 5)
        assertEquals("00:05", pollingTimeLabel(latest, latest))
        assertEquals("12-31 23:59", pollingTimeLabel(LocalDateTime(2026, 12, 31, 23, 59), latest))
    }
}
