package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class CompressionMemoryWorkflowTest {
    private val assistant = Assistant(enableEmergentMemory = true, allowConversationSystemPrompt = true)
    private val conversation = Conversation(assistantId = assistant.id, messageNodes = emptyList(), customSystemPrompt = "独立")
    private val target = conversation.emergentMemoryTarget(assistant)
    private val fact = CompressionMemory("event", "约定在西湖碰面", "西湖之约", listOf("西湖", "杭州"))
    private val settings = Settings(assistants = listOf(assistant))

    @Test
    fun retriesUnrelatedChangesWithoutOverwritingEditedTargets() = runBlocking {
        val expected = AssistantMemory(1, "原内容")
        var rows = listOf(expected)
        var attempts = 0
        val committed = commitLongMemory(expected, "合并后", { rows }) { current ->
            if (++attempts == 1) {
                rows = rows + AssistantMemory(2, "新增")
                null
            } else {
                assertEquals(rows, current)
                1
            }
        }
        assertEquals(1, committed)
        assertEquals(2, attempts)
        assertNull(commitLongMemory(null, "新增", { rows }) { error("duplicate") })
        rows = listOf(expected.copy(content = "手动修改"))
        try {
            commitLongMemory(expected, "合并后", { rows }) { throw AssertionError("stale update") }
            fail()
        } catch (_: IllegalStateException) {
            assertEquals("手动修改", rows.single().content)
        }
    }

    @Test
    fun literalTriggersAndSharedPhrasesPreserveIndependentEvents() = runBlocking {
        val entries = listOf(
            SummaryEntry("E1", "方向", "开发工具", 1, 1),
            SummaryEntry("E2", "项目", "开发工具入选决赛", 1, 1),
        )
        val pipeline = CompressionMemoryWorkflow { prompt ->
            assertTrue(STICKER_MEMORY_RULE in prompt)
            """{"decisions":[
                {"inputIndex":0,"action":"long_add","content":"开发工具"},
                {"inputIndex":1,"action":"event_add","title":"项目","keywords":["C++","Node.js","RikkaHub 2.0"],"content":"开发工具入选决赛，开始准备现场演示"}
            ]}"""
        }
        val ops = pipeline.planExpiredEntries(entries, assistant.copy(enableMemory = true), CompressionSpeakers("甲","乙"), emptyList())
        assertEquals(2, ops.size)
        assertEquals(listOf("C++", "Node.js", "RikkaHub 2.0"), ops.last().memory.keywords)
    }

    @Test
    fun genericTriggersFallBackToTheEventTitle() = runBlocking {
        val pipeline = CompressionMemoryWorkflow {
            """{"decisions":[{"inputIndex":0,"action":"event_add","title":"西湖之约","keywords":["今天"],"content":"在西湖见面"}]}"""
        }
        val ops = pipeline.planExpiredEntries(
            listOf(SummaryEntry("E1", "碰面", "在西湖见面", 1, 1)), assistant, CompressionSpeakers("甲","乙"), emptyList(),
        )
        assertEquals(listOf("西湖之约"), ops.single().memory.keywords)
    }

    @Test
    fun missingRouteDoesNotCountAsAnExplicitSkip() = runBlocking {
        val entry = SummaryEntry("E1", "项目", "项目有进展", 1, 1)
        suspend fun plan(decisions: String) = CompressionMemoryWorkflow { """{"decisions":$decisions}""" }
            .planExpiredEntries(listOf(entry), assistant, CompressionSpeakers("甲", "乙"), emptyList())
        assertTrue(plan("""[{"inputIndex":0,"action":"skip"}]""").isEmpty())
        val conflict = """[{"inputIndex":0,"action":"skip"},{"inputIndex":0,"action":"event_add","content":"项目进展"}]"""
        assertTrue(runCatching { plan(conflict) }.exceptionOrNull() is IllegalArgumentException)
        val disabled = assistant.copy(enableMemory = false, enableEmergentMemory = false)
        val failure = runCatching {
            CompressionMemoryWorkflow { error("must not generate") }.planExpiredEntries(
                listOf(entry), disabled, CompressionSpeakers("甲", "乙"), emptyList(),
            )
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure.message.orEmpty().contains("No writable"))
        try {
            plan("[]")
            fail()
        } catch (_: IllegalArgumentException) {
            Unit
        }
    }

    @Test
    fun preservesBookScopeAndRejectsConcurrentChanges() {
        val initial = settings.commitEventMemory(conversation, target, null, null, fact)
        val book = initial.lorebooks.single()
        val entry = book.entries.single()
        assertEquals(InjectionPosition.AT_DEPTH, entry.position)
        assertEquals(2, entry.injectDepth)
        assertEquals("conversation:${conversation.id}", book.emergentMemoryOwnerKey)
        assertTrue(initial.assistants.single().lorebookIds.isEmpty())
        val changed = fact.copy(content = "改到断桥")
        val updated = initial.commitEventMemory(conversation, target, book, entry.id.toString(), changed)
        assertEquals(entry.copy(content = changed.content), updated.lorebooks.single().entries.single())
        assertSame(updated, updated.commitEventMemory(conversation, target, book, entry.id.toString(), fact))
        val additional = fact.copy(content = "第二条事件")
        val appended = updated.commitEventMemory(conversation, target, book, null, additional)
        assertEquals(listOf(changed.content, additional.content), appended.lorebooks.single().entries.map { it.content })
        val merged = appended.commitEventMemory(conversation, target, updated.lorebooks.single(), entry.id.toString(), fact)
        assertEquals(listOf(fact.content, additional.content), merged.lorebooks.single().entries.map { it.content })
        assertSame(initial, initial.commitEventMemory(conversation.copy(id = Uuid.random()), target, book, null, changed))
        val shared = conversation.copy(customSystemPrompt = null)
        val result = settings.commitEventMemory(shared, shared.emergentMemoryTarget(assistant), null, null, fact)
        assertEquals(setOf(result.lorebooks.single().id), result.assistants.single().lorebookIds)
    }

    @Test
    fun planExpiredEntriesPreMatchesAndRoutesEachEntryOnce() = runBlocking {
        val existing = listOf(
            ComparedMemory(
                id = "ev-tsinghua",
                memory = CompressionMemory(
                    kind = "event",
                    title = "清华哥关系与分寸",
                    keywords = listOf("清华哥", "高中同桌"),
                    content = "清华哥是高中同桌，说话理智有问必答。",
                ),
            ),
        )
        val entries = listOf(
            SummaryEntry("E1", "清华哥社交方式", "用户接受了清华哥这种只聊技术不提供情绪价值的相处模式。", 1, 1, "2026-12-17"),
            SummaryEntry("E2", "退出人机恋圈子", "用户最终决定退出人机恋圈子，专注求职与出国规划。", 1, 1, "2026-12-18"),
        )
        var capturedPrompt = ""
        val pipeline = CompressionMemoryWorkflow { prompt ->
            capturedPrompt = prompt
            """{"decisions":[
                {"inputIndex":0,"action":"event_update","id":"ev-tsinghua","title":"清华哥关系与分寸","keywords":["清华哥","信息接口"],"content":"清华哥是高中同桌，用户已接受他只聊技术不提供情绪价值的相处方式。"},
                {"inputIndex":1,"action":"long_add","content":"用户已决定退出人机恋圈子，专注求职与出国规划。"}
            ]}"""
        }
        val ops = pipeline.planExpiredEntries(
            entries = entries,
            assistant = assistant.copy(enableMemory = true),
            speakers = CompressionSpeakers("用户", "助手"),
            existing = existing,
        )
        assertTrue(capturedPrompt.contains("\"matchedEventIds\":[\"ev-tsinghua\"]"))
        assertEquals(2, ops.size)
        assertEquals("ev-tsinghua", ops[0].id)
        assertEquals("event", ops[0].memory.kind)
        assertNull(ops[1].id)
        assertEquals("long", ops[1].memory.kind)
    }

    @Test
    fun planExpiredEntriesSuppressesCrossKindDuplicateBetweenLongAndEvent() = runBlocking {
        val entries = listOf(
            SummaryEntry("E1", "退出圈子A", "用户决定退出人机恋圈子并专注求职与出国读书。", 1, 1, "2026-12-18"),
            SummaryEntry("E2", "退出圈子B", "用户决定退出人机恋圈子并专注求职与出国读书。", 1, 1, "2026-12-18"),
        )
        val pipeline = CompressionMemoryWorkflow {
            """{"decisions":[
                {"inputIndex":0,"action":"long_add","content":"用户决定退出人机恋圈子并专注求职与出国读书。"},
                {"inputIndex":1,"action":"event_add","title":"退出圈子","keywords":["人机恋","退出圈子"],"content":"用户决定退出人机恋圈子并专注求职与出国读书。"}
            ]}"""
        }
        val ops = pipeline.planExpiredEntries(
            entries = entries,
            assistant = assistant.copy(enableMemory = true),
            speakers = CompressionSpeakers("用户", "助手"),
            existing = emptyList(),
        )
        assertEquals(1, ops.size)
        assertEquals("long", ops.single().memory.kind)
    }
}
