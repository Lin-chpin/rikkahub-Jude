package me.rerere.rikkahub.data.mcp

import kotlinx.serialization.json.Json
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.McpTaskStepKind
import me.rerere.ai.ui.McpTaskStepRecord
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.buildUserQuote
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.uuid.Uuid

class McpTaskRecordTest {
    private val localTime = ZonedDateTime.of(2026, 1, 15, 9, 5, 0, 0, ZoneId.systemDefault())
        .toInstant().toEpochMilli()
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
    fun longSummarySurvivesDisplayAndInjectionAmongSixLatestUnarchivedTasksInRange() {
        val summary = "摘要开头" + "正文".repeat(2500) + "摘要结尾"
        val saved = task.copy(taskId = "2", summary = summary, progressAfterSummary = listOf("后续进展"))
        val expected = "$summary\n- 后续进展"
        assertEquals(expected, saved.compactProgress())

        val conversation = (1..9).fold(base) { current, index ->
            val record = if (index == 2) saved else task.copy(taskId = "$index", summary = "记录$index")
            current.withMcpTaskRecord(record.copy(active = false, endedAtMs = 456L))
        }
        val archived = conversation.copy(compressedMessageNodeIds = setOf(conversation.messageNodes[5].id))
        val prompt = requireNotNull(archived.recordSummaryPrompt(1..8))
        assertTrue(expected in prompt)
        assertEquals(listOf("记录3", "记录4", "记录6", "记录7", "记录8"), prompt.lines().filter { it.startsWith("记录") })
    }

    @Test
    fun cappedStepsPreserveBillFailuresAndNotesWithoutReplayingArguments() {
        var current = task
        repeat(130) { n ->
            val step = McpTaskStepRecord(n.toString(), localTime, McpTaskStepKind.TOOL, "check", "done", "SECRET", "LOG", n > 0)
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
        assertEquals("09:05 check：done（失败）", current.archivedActions.first())
        assertTrue(current.archivedActions.drop(1).all { it == "09:05 check：done" })
        assertFalse("note0" in current.compactProgress())
        assertFalse("SECRET" in current.compactProgress())
        assertFalse("LOG" in current.compactProgress())
        val serialized = Json.encodeToString(UIMessageAnnotation.serializer(), current)
        assertTrue("mcp_task_record" in serialized)
        assertEquals(current, Json.decodeFromString(UIMessageAnnotation.serializer(), serialized))
    }

    @Test
    fun manualEditKeepsEvictedFactsUntilRebuildWithoutReplayingTheArchive() {
        var current = task.copy(
            summary = "手动摘要", summaryEdited = true,
            archivedNotes = listOf("早期笔记"), archivedActions = listOf("旧工具：完成"),
        )
        repeat(422) { i ->
            val step = McpTaskStepRecord(
                id = i.toString(), timestampMs = localTime, kind = McpTaskStepKind.AI, summaryText = "发言$i",
            )
            current = current.appendRound(null, listOf(step), listOf("笔记$i"), passed = false)
        }
        assertEquals(listOf("早期笔记") + (0..381).map { "笔记$it" }, current.archivedNotes)
        assertEquals(listOf("旧工具：完成") + (0..301).map { "09:05 发言：发言$it" }, current.archivedActions)
        assertEquals("笔记382", current.rollingNotes.first())
        assertEquals("302", current.steps.first().id)
        assertTrue(current.summaryEdited)
        val expected = "手动摘要" + (418..421).joinToString("") { "\n- 笔记$it\n- 发言：发言$it" }
        assertEquals(expected, current.compactProgress())
        val prompt = base.withMcpTaskRecord(current).recordSummaryPrompt()!!
        assertTrue(expected in prompt)
        assertFalse("早期笔记" in prompt || "旧工具" in prompt || "09:05" in prompt)
        val serialized = Json.encodeToString(McpTaskRecord.serializer(), current)
        assertEquals(current, Json.decodeFromString(McpTaskRecord.serializer(), serialized))
    }

    @Test
    fun timedActionKeepsOneBoundedLineAndNeverIncludesToolDetails() {
        val speech = McpTaskStepRecord(
            id = "a", timestampMs = localTime, kind = McpTaskStepKind.AI,
            summaryText = "前\r\n后" + "好".repeat(96) + "超出",
        )
        assertEquals("09:05 莉卡：前 后" + "好".repeat(96) + "超出", speech.timedActionTitle("莉卡"))
        assertEquals("发言：" + "好".repeat(319) + "…", speech.copy(summaryText = "好".repeat(321)).actionTitle())
        val tool = McpTaskStepRecord(
            "b", localTime, McpTaskStepKind.TOOL, "send", "send · 内容\n换行", "SECRET", "LOG", false,
        )
        assertEquals("09:05 send：内容 换行（失败）", tool.timedActionTitle())
        assertEquals("send：内容\n换行（失败）", tool.actionTitle())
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
        val long = step.copy(summaryText = "鼓".repeat(121))
        assertEquals("send：" + "鼓".repeat(119) + "…", long.actionTitle())
        assertEquals("- send：" + "鼓".repeat(119) + "…", task.copy(steps = listOf(long)).compactProgress())
    }

    @Test
    fun replyOnlyTasksFallBackToCountsAndKeepAnExplicitUserQuote() {
        fun reply(text: String, owner: String) = UIMessage.assistant(text).copy(
            annotations = listOf(UIMessageAnnotation.McpTaskReplySource(owner, "server")),
        ).toMessageNode()
        val first = reply("完整原文", task.taskId)
        val second = reply("下一条", task.taskId)
        val other = reply("其他任务正文", "other")
        val start = base.withMcpTaskRecord(task)
        val history = start.copy(messageNodes = start.messageNodes + first + other + second)
        assertEquals(listOf(message), history.messagesForGeneration())
        assertEquals("完整原文", history.currentMessages[1].toText())
        assertTrue("1 条消息" in requireNotNull(history.mcpTaskSummaryPrompt(0..2)))
        val progress = requireNotNull(history.mcpTaskSummaryPrompt())
        assertTrue("2 条消息" in progress)
        assertFalse("完整原文" in progress || "下一条" in progress || "其他任务正文" in progress)
        val quote = history.buildUserQuote(first.id, first.currentMessage.id)
        val user = UIMessage.user("解释一下").copy(quote = quote)
        val quoted = history.copy(messageNodes = history.messageNodes + user.toMessageNode())
        assertEquals(listOf(message, user), quoted.messagesForGeneration())
        assertEquals("完整原文", quoted.messagesForGeneration().last().quote?.bodySnapshot)
        val legacy = task.copy(active = false, steps = listOf(
            McpTaskStepRecord("1", 100L, McpTaskStepKind.AI, summaryText = "完整原文", deliveredToChat = true),
        ))
        val ended = history.withMcpTaskRecord(legacy)
        assertFalse("完整原文" in requireNotNull(ended.mcpTaskSummaryPrompt(excludeTaskId = "other")))
    }

    @Test
    fun replyMetadataIsOptionalAndRoundTripsLocally() {
        val legacy = Json.decodeFromString(
            McpTaskStepRecord.serializer(),
            """{"id":"a","timestampMs":123,"kind":"AI","summaryText":"旧记录"}""",
        )
        assertFalse(legacy.deliveredToChat)
        assertNull(legacy.chatMessageId)
        val source = UIMessageAnnotation.McpTaskReplySource("task", "server", "演示", 2)
        val encoded = Json.encodeToString(UIMessageAnnotation.serializer(), source)
        assertTrue("mcp_task_reply" in encoded)
        assertEquals(source, Json.decodeFromString(UIMessageAnnotation.serializer(), encoded))
    }

    @Test
    fun clippingPreservesPairsSentencesAndWholeTailLines() {
        assertEquals("", "甲".clipAtSafeBoundary(0))
        assertEquals("…", "🚀乙".clipAtSafeBoundary(1))
        assertEquals("甲…", "甲🚀乙".clipAtSafeBoundary(3))
        assertEquals("甲🚀乙", "甲🚀乙".clipAtSafeBoundary(4))
        assertEquals("阶段完成。…", "阶段完成。下一步交付".clipAtSafeBoundary(8))
        val lines = listOf("更早", "第2行", "最后")
        assertEquals(lines.takeLast(2), takeTailLinesByBudget(lines, 6))
        assertEquals(lines.takeLast(1), takeTailLinesByBudget(lines, 5))
        assertTrue(takeTailLinesByBudget(lines, 1).isEmpty())
    }

    @Test
    fun recentActionsInterleaveWithNotesAndSkipDeliveredRepliesWithoutDisplacingLegacyOnes() {
        val current = (1..10).fold(task) { record, n ->
            val tool = McpTaskStepRecord("t$n", n * 10L, McpTaskStepKind.TOOL, "检查", "工具$n")
            val speech = McpTaskStepRecord("s$n", n * 10L + 1, McpTaskStepKind.AI, summaryText = "回复$n",
                deliveredToChat = n >= 9, chatMessageId = if (n >= 9) "id$n" else null)
            record.appendRound(null, listOf(tool, speech), listOf("笔记$n"), false)
        }
        val expected = buildList {
            for (n in 3..10) {
                if (n >= 6) add("- 检查：工具$n")
                if (n in 6..8) add("- 发言：回复$n")
                add("- 笔记$n")
            }
        }
        assertEquals(expected, current.compactProgress().lines())
        val edited = current.copy(summary = "已整理")
            .appendRound(null, current.steps.takeLast(1), listOf("新笔记"), false)
        assertEquals("已整理\n- 新笔记", edited.compactProgress())
        val long = current.copy(rollingNotes = List(10) { "长".repeat(159) + it })
        assertTrue(long.compactProgress().length <= 1600)
        assertTrue(long.compactProgress().startsWith("- "))
    }

    @Test
    fun pollingGetsOnlyOtherEndedTasksAndTopBarUsesLiveRecords() {
        val conversation = base.withMcpTaskRecord(task.copy(summary = "正在工作"))
            .withMcpTaskRecord(task.copy(taskId = "other", active = false, summary = "已收尾"))
            .withMcpTaskRecord(task.copy(taskId = "own", active = false, summary = "自身记录"))
        assertEquals(listOf("task"), conversation.activeMcpTaskRecords().map { it.taskId })
        val prompt = requireNotNull(conversation.mcpTaskSummaryPrompt(excludeTaskId = "own"))
        assertTrue("已收尾" in prompt)
        assertFalse("正在工作" in prompt || "自身记录" in prompt)
        val stale = base.withMcpTaskRecord(task.copy(pollingProcessId = "previous"))
        assertTrue(stale.activeMcpTaskRecords().isEmpty())
    }

    @Test
    fun finishControlUnsubscribesOnlyItsOwnListener() {
        val calls = mutableListOf<String>()
        val id = Uuid.random()
        val callback: (Uuid, String) -> Unit = { window, task ->
            assertEquals(id, window)
            calls.add(task)
        }
        val first = McpTaskControl.listen(callback)
        val second = McpTaskControl.listen(callback)
        try {
            first()
            first()
            McpTaskControl.finish(id, "one")
            second()
            McpTaskControl.finish(id, "two")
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
