package me.rerere.rikkahub.data.mcp

import kotlinx.serialization.json.Json
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.McpTaskStepKind
import me.rerere.ai.ui.McpTaskStepRecord
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class McpTaskRecordTest {
    private val task = McpTaskRecord("task", "server", "demo", startedAtMs = 123L)
    private val message = UIMessage.user("进展如何")
    private val base = Conversation(
        assistantId = Uuid.random(), messageNodes = listOf(message.toMessageNode()), compressedSummary = "前情",
    )

    @Test
    fun upsertRetainsNodeAndSeparatesHistoryFromTransientProgress() {
        val first = base.withMcpTaskRecord(task)
        val next = first.withMcpTaskRecord(task.copy(rollingNotes = listOf("阶段完成")))
        assertEquals(first.messageNodes.map { it.id }, next.messageNodes.map { it.id })
        assertEquals(first.messageNodes.last().currentMessage.id, next.messageNodes.last().currentMessage.id)
        assertEquals(listOf(message), next.currentMessages)
        assertEquals(listOf(message), next.messagesForGeneration())
        assertEquals("前情", next.compressedSummary)
        assertNull(next.recordSummaryPrompt(0..0))
        assertTrue(next.recordSummaryPrompt()!!.contains("阶段完成"))
        val saved = next.withMcpTaskRecord(task.copy(summary = "- 构建：通过", rollingNotes = listOf("旧进展")))
        assertFalse(saved.recordSummaryPrompt()!!.contains("旧进展"))
        assertTrue(saved.recordSummaryPrompt()!!.contains("- 构建：通过"))
        assertNull(saved.copy(compressedMessageNodeIds = setOf(saved.messageNodes.last().id)).recordSummaryPrompt())
    }

    @Test
    fun cappedStepsPreserveBillFailuresAndNotesWithoutReplayingArguments() {
        var current = task
        repeat(130) { n ->
            val step = McpTaskStepRecord(n.toString(), 1, McpTaskStepKind.TOOL, "check", "done", "SECRET", "LOG", n > 0)
            current = current.appendRound(TokenUsage(10, 2, 5), listOf(step), listOf("note$n"), passed = true)
        }
        assertEquals(130, current.inferenceCount)
        assertEquals(130, current.passCount)
        assertEquals(130, current.toolCallCount)
        assertEquals(1, current.failedToolCallCount)
        assertEquals(1560L, current.totalTokens)
        assertEquals(50, current.cacheHitPercent)
        assertEquals(120, current.steps.size)
        assertEquals("10", current.steps.first().id)
        assertEquals(40, current.rollingNotes.size)
        assertEquals("note90", current.rollingNotes.first())
        assertEquals((0..89).map { "note$it" }, current.archivedNotes)
        assertEquals(10, current.archivedActions.size)
        assertEquals("check：done（失败）", current.archivedActions.first())
        assertTrue(current.archivedActions.drop(1).all { it == "check：done" })
        assertFalse("note0" in current.compactProgress())
        assertFalse("SECRET" in current.compactProgress())
        assertFalse("LOG" in current.compactProgress())
        val serialized = Json.encodeToString(UIMessageAnnotation.serializer(), current)
        assertTrue("mcp_task_record" in serialized)
        assertEquals(current, Json.decodeFromString(UIMessageAnnotation.serializer(), serialized))
    }

    @Test
    fun oldCardsDefaultToNoFailureAndToolPreviewsAvoidDuplicateLabels() {
        val legacy = Json.decodeFromString(
            McpTaskRecord.serializer(),
            """{"taskId":"t","serverId":"s","serverName":"n","startedAtMs":42}""",
        )
        assertFalse(legacy.summaryFailed)
        assertTrue(legacy.archivedActions.isEmpty() && legacy.archivedNotes.isEmpty())
        val step = McpTaskStepRecord("a", 0, McpTaskStepKind.TOOL, "send", "send · 成功")
        assertEquals("send：成功", step.actionTitle())
        val failed = step.copy(summaryText = "send · 失败", succeeded = false)
        assertEquals("send：失败", failed.actionTitle())
        assertEquals("send：失败", failed.copy(summaryText = "失败").actionTitle())
        assertEquals("send：再听一遍（失败）", failed.copy(summaryText = "再听一遍").actionTitle())
        assertEquals("send：再听一遍（失败）", failed.copy(summaryText = "再听一遍（失败）").actionTitle())
        val long = step.copy(summaryText = "鼓".repeat(80))
        assertEquals("send：" + "鼓".repeat(60), long.actionTitle())
        assertEquals("- send：" + "鼓".repeat(60), task.copy(steps = listOf(long)).compactProgress())
    }

    @Test
    fun finishControlUnsubscribesOnlyItsOwnListener() {
        val calls = mutableListOf<String>()
        val callback: (String) -> Unit = { calls.add(it) }
        val first = McpTaskControl.listen(callback)
        val second = McpTaskControl.listen(callback)
        try {
            first()
            first()
            McpTaskControl.finish("one")
            second()
            McpTaskControl.finish("two")
            assertEquals(listOf("one"), calls)
        } finally {
            first()
            second()
        }
    }

    @Test
    fun manualSummaryStillIncludesNewFacts() {
        val next = task.copy(summary = "- 开始：下载", summaryEdited = true)
            .appendRound(null, emptyList(), listOf("下载完成"), passed = true)
        assertTrue(next.compactProgress().contains("下载完成"))
        assertTrue(next.compactProgress().contains("开始：下载"))
    }
}
