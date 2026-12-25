package me.rerere.rikkahub.service

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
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
    fun readsFreshExclusionsAfterFirstBookIsBound() = runBlocking {
        val active = assistant.copy(enableMemory = true, allowConversationPromptInjection = true)
        var snapshot = settings.copy(assistants = listOf(active))
        var current = conversation
        val memories = mutableListOf<AssistantMemory>()
        val result = referencesAfterMemoryWrite(
            write = {
                memories += AssistantMemory(1, "长期忌口辣椒")
                snapshot = snapshot.commitEventMemory(current, current.emergentMemoryTarget(active), null, null, fact) {
                    current = current.copy(lorebookIds = current.lorebookIds + it)
                }
            },
            onFailure = { fail() },
        ) { compressionKnownContext(snapshot, active, current, memories, emptyList(), null) }
        assertEquals(setOf("长期忌口辣椒", fact.content), result.dedupeTargets.map { it.body }.toSet())
        val exclusions = result.promptSection.substringAfter("<already_known_do_not_repeat>")
        assertTrue("长期忌口辣椒" in exclusions && fact.content in exclusions)
        assertTrue(STICKER_MEMORY_RULE in result.promptSection)
    }

    @Test
    fun failedAndTimedOutWritesStillReadReferencesButCallerCancellationStopsCompression() = runBlocking {
        val failures = mutableListOf<Exception?>()
        var reads = 0
        suspend fun runWrite(write: suspend () -> Unit) = referencesAfterMemoryWrite(
            write, { failures.add(it) }, timeoutMillis = 100,
        ) {
            reads++
            CompressionKnownContextData("", emptyList())
        }
        runWrite { error("invalid response") }
        runWrite { awaitCancellation() }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { runWrite { awaitCancellation() } }
        job.cancelAndJoin()
        assertEquals(2, reads)
        assertEquals(2, failures.size)
        assertTrue(failures.first() is IllegalStateException)
        assertNull(failures.last())
    }

    @Test
    fun stickerIsToneOnlyUnlessThereIsAnExplicitCodeAgreement() = runBlocking {
        val pipeline = CompressionMemoryWorkflow { prompt ->
            assertTrue(STICKER_MEMORY_RULE in prompt)
            """{"operations":[{"action":"add","memory":{"kind":"long","content":"[表情:得意]"}},{"action":"add","memory":{"kind":"long","content":"双方约定眨眼代表报平安"}}]}"""
        }
        val result = pipeline.plan("约定暗号", assistant.copy(enableMemory = true), CompressionSpeakers("甲", "乙"), emptyList())
        assertEquals(listOf("双方约定眨眼代表报平安"), result.map { it.memory.content })
    }

    @Test
    fun skipsOldOnlyAndDisabled() {
        val id = Uuid.random()
        assertFalse(shouldWriteCompressionMemory(assistant, setOf(id), setOf(id)))
        assertFalse(shouldWriteCompressionMemory(Assistant(), setOf(id), emptySet()))
        assertTrue(shouldWriteCompressionMemory(assistant, setOf(id), emptySet()))
    }

    @Test
    fun filtersDisabledDestinationAndBadTriggers() = runBlocking {
        var calls = 0
        val pipeline = CompressionMemoryWorkflow {
            calls++
            """{"operations":[{"action":"add","memory":{"kind":"long","content":"不吃辣"}},
                {"action":"add","memory":{"kind":"event","title":"聚会","content":"吃饭","keywords":["杭州","今天"]}},
                {"action":"add","memory":{"kind":"event","title":"聚会","content":"吃饭","keywords":["杭州","西.*"]}},
                {"action":"update","id":"old","memory":{"kind":"event","title":"西湖之约","content":"约定在西湖碰面","keywords":["西湖","开心","杭州","西.*"]}}]}"""
        }
        val old = listOf(ComparedMemory("old", fact.copy(content = "约好见面")))
        assertEquals(listOf(CompressionMemoryOperation("old", fact)),
            pipeline.plan("见面吧", assistant, CompressionSpeakers("甲","乙"), old))
        assertEquals(1, calls)
    }

    @Test
    fun onlyOffersNearestFiveAndRejectsForeignUpdate() = runBlocking {
        val old = (1..61).map { ComparedMemory("id$it", fact.copy(content = "西湖$it")) } +
            ComparedMemory("foreign", CompressionMemory("long", "西湖"))
        val prompts = mutableListOf<String>()
        val pipeline = CompressionMemoryWorkflow {
            prompts += it
            if (prompts.size == 1) {
                """{"items":[{"kind":"event","title":"湖","content":"湖边见","keywords":["西湖","杭州"]},
                    {"kind":"event","title":"夜游","content":"夜里乘船","keywords":["西湖","画舫"]}]}"""
            } else {
                """{"decisions":[{"candidateIndex":0,"action":"update","id":"foreign","merged":{"kind":"event","title":"湖","content":"杭州","keywords":["西湖","杭州"]}},
                    {"candidateIndex":1,"action":"add"}]}"""
            }
        }
        val result = pipeline.plan("西湖碰面和夜游", assistant.copy(enableMemory = true), CompressionSpeakers("甲","乙"), old)
        assertEquals(2, prompts.size)
        assertFalse(prompts.last().contains("foreign"))
        assertEquals(5, Regex("id[0-9]+").findAll(prompts.last()).map { it.value }.toSet().size)
        assertEquals(listOf("夜里乘船"), result.map { it.memory.content })
    }

    @Test
    fun directPlanRejectsDuplicateAndCrossTypeUpdatesWhileKeepingIndependentAdditions() = runBlocking {
        var calls = 0
        val old = ComparedMemory("known", CompressionMemory("long", "原偏好"))
        val pipeline = CompressionMemoryWorkflow {
            calls++
            """{"operations":[
                {"action":"update","id":"known","memory":{"kind":"event","title":"跨类","keywords":["清晨","校园"],"content":"见面"}},
                {"action":"update","id":"known","memory":{"kind":"long","content":"新偏好"}},
                {"action":"update","id":"known","memory":{"kind":"long","content":"重复更新"}},
                {"action":"add","memory":{"kind":"long","content":"原偏好"}},
                {"action":"add","memory":{"kind":"long","content":"可靠的新事实"}}]}"""
        }
        val result = pipeline.plan("新的可靠事实与偏好", assistant.copy(enableMemory = true), CompressionSpeakers("甲", "乙"), listOf(old))
        assertEquals(1, calls)
        assertEquals(listOf("known", null), result.map { it.id })
        assertEquals(listOf("新偏好", "可靠的新事实"), result.map { it.memory.content })
    }

    @Test
    fun preservesBookScopeAndRejectsConcurrentChanges() {
        val initial = settings.commitEventMemory(conversation, target, null, null, fact) {}
        val book = initial.lorebooks.single()
        val entry = book.entries.single()
        assertEquals(InjectionPosition.AT_DEPTH, entry.position)
        assertEquals(2, entry.injectDepth)
        assertEquals("conversation:${conversation.id}", book.emergentMemoryOwnerKey)
        assertTrue(initial.assistants.single().lorebookIds.isEmpty())
        val changed = fact.copy(content = "改到断桥")
        val updated = initial.commitEventMemory(conversation, target, book, entry.id.toString(), changed) { fail() }
        assertEquals(entry.copy(content = changed.content), updated.lorebooks.single().entries.single())
        assertSame(updated, updated.commitEventMemory(conversation, target, book, null, fact) { fail() })
        assertSame(initial, initial.commitEventMemory(conversation.copy(id = Uuid.random()), target, book, null, changed) { fail() })
        val shared = conversation.copy(customSystemPrompt = null)
        val result = settings.commitEventMemory(shared, shared.emergentMemoryTarget(assistant), null, null, fact) {}
        assertEquals(setOf(result.lorebooks.single().id), result.assistants.single().lorebookIds)
    }

    @Test
    fun planExpiredEntriesPreMatchesBlocksDuplicateIndexAndCrossKindWrite() = runBlocking {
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
                {"inputIndex":0,"action":"long_add","content":"用户接受了清华哥这种只聊技术不提供情绪价值的相处模式。"},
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
