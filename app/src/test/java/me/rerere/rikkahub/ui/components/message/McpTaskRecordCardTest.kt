package me.rerere.rikkahub.ui.components.message

import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.mcp.withMcpTaskRecord
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.pages.chat.chatTaskRows
import me.rerere.rikkahub.ui.pages.chat.needsSummaryRetry
import me.rerere.rikkahub.ui.pages.chat.taskMemoryTokens
import org.junit.Assert.*
import org.junit.Test

class McpTaskRecordCardTest {
    @Test
    fun runningTasksOnlyAppearForSelectionOrTheExactJumpTarget() {
        val active = McpTaskRecord("a", "server", "demo", startedAtMs = 0, active = true)
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
            .withMcpTaskRecord(active)
            .withMcpTaskRecord(active.copy(taskId = "b", active = false))
            .withMcpTaskRecord(active.copy(taskId = "c"))
        val rows = conversation.messageNodes
        assertEquals(listOf(rows[1]), rows.chatTaskRows())
        assertEquals(listOf(rows[1], rows[2]), rows.chatTaskRows(targetId = rows[2].id))
        assertEquals(rows, rows.chatTaskRows(selecting = true))
        val ended = conversation.withMcpTaskRecord(active.copy(active = false))
        assertEquals(rows.take(2).map { it.id }, ended.messageNodes.chatTaskRows().map { it.id })
    }

    @Test
    fun formatsCardAndDetailCountsWithTheSamePrecision() {
        for ((count, expected) in listOf(
            999L to "999", 1000L to "1.0K", 2928L to "2.9K", 269666L to "269.7K",
            1000000L to "1.00M", 1250000L to "1.25M",
        )) assertEquals(expected, formatCompactTokenCount(count))
    }

    @Test
    fun retryOnlyForEndedUnfinishedRecordsIncludingLegacyOnes() {
        val empty = McpTaskRecord("task", "server", "demo", startedAtMs = 0, active = false)
        assertFalse(empty.needsSummaryRetry())
        assertTrue(empty.copy(summaryFailed = true).needsSummaryRetry())
        val legacy = empty.copy(rollingNotes = listOf("进展"))
        assertTrue(legacy.needsSummaryRetry())
        assertFalse(legacy.copy(active = true).needsSummaryRetry())
        assertFalse(legacy.copy(summary = "已整理").needsSummaryRetry())
        assertTrue(empty.copy(archivedActions = listOf("旧动作")).needsSummaryRetry())
        val failedEdit = legacy.copy(summary = "手写记忆", summaryEdited = true, summaryFailed = true)
        assertTrue(failedEdit.needsSummaryRetry())
        assertFalse(failedEdit.copy(active = true).needsSummaryRetry())
    }

    @Test
    fun taskMemoryEstimateIsForThisTextOnly() {
        assertEquals(0, taskMemoryTokens(" \n "))
        assertEquals(3, taskMemoryTokens("中文abcd"))
        assertEquals(4, taskMemoryTokens("  中文abcde  "))
    }
}
