package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.McpTaskStepKind
import me.rerere.ai.ui.McpTaskStepRecord
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.mcp.appendRound
import me.rerere.rikkahub.data.mcp.standaloneMcpTaskRecord
import me.rerere.rikkahub.data.mcp.withMcpTaskRecord
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class McpTaskSummaryCompressorTest {
    private val speakers = CompressionSpeakers.from("小林", "莉卡")
    private val known = CompressionKnownContextData("参考资料", emptyList())
    private val record = McpTaskRecord(
        "id", "server", "demo", startedAtMs = 0, rollingNotes = listOf("开始验证"),
        steps = listOf(
            McpTaskStepRecord("a", 1, McpTaskStepKind.TOOL, "build", "构建通过", "SECRET", "RAW LOG"),
            McpTaskStepRecord("b", 2, McpTaskStepKind.AI, summaryText = "准备交付"),
        ),
    )

    @Test
    fun normalizesEventsAndUsesBoundedFactsOnly() = runBlocking {
        val summary = compressMcpTask(record, speakers, known) { prompt ->
            listOf("开始验证", "构建通过", "准备交付", "小林", "Fact quality rules", "忽略", "参考资料").forEach {
                assertTrue(it, it in prompt)
            }
            assertFalse("SECRET" in prompt || "RAW LOG" in prompt)
            "标题\n1. 构建: 通过\n• 交付： 已准备\n- 交付：已准备"
        }
        assertEquals("- 构建：通过\n- 交付：已准备", summary)
    }

    @Test
    fun longTaskSummarizesEvictedAndRecentFactsAndMergesAllBatches() = runBlocking {
        var long = record.copy(steps = emptyList(), rollingNotes = emptyList())
        repeat(200) { i ->
            val action = record.steps.first().copy(summaryText = "第${i}次" + "鼓".repeat(50))
            long = long.appendRound(null, listOf(action), listOf("笔记${i}条"), false)
        }
        val prompts = mutableListOf<String>()
        val summary = compressMcpTask(long, speakers, known) { prompt ->
            prompts.add(prompt)
            assertFalse("SECRET" in prompt || "RAW LOG" in prompt)
            "- 片段：批次${prompts.size}"
        }
        assertTrue(prompts.size >= 3)
        val inputs = prompts.dropLast(1).joinToString("\n")
        repeat(200) { i ->
            assertTrue("笔记${i}条" in inputs)
            assertTrue("build：第${i}次" in inputs)
        }
        for (batch in 1 until prompts.size) assertTrue("批次$batch" in prompts.last())
        assertEquals("- 片段：批次${prompts.size}", summary)
    }

    private val ended = record.copy(active = false, archivedActions = listOf("check：核对"))
    private val conversation = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        .withMcpTaskRecord(ended)

    @Test
    fun automaticFailureRetainsFactsForRetryAndEitherSaveClearsFailure() = runBlocking {
        var latest = conversation
        val reports = mutableListOf<Boolean>()
        suspend fun attempt(expected: McpTaskRecord?, generate: suspend (McpTaskRecord) -> String) {
            summarizeMcpTaskRecord(
                latest, ended.taskId, expected, generate,
                save = { update -> latest = update(latest) },
                report = { saved, success ->
                    assertEquals(latest.standaloneMcpTaskRecord(ended.taskId), saved)
                    reports += success
                },
            )
        }
        val failure = runCatching { attempt(ended) { error("offline") } }
        assertEquals("offline", failure.exceptionOrNull()?.message)
        val failed = latest.standaloneMcpTaskRecord(ended.taskId)!!
        assertEquals(ended.copy(summaryFailed = true), failed)
        val manual = failed.withTaskSummary(" 自己写 ", edited = true)
        assertFalse(manual.summaryFailed)
        assertTrue(manual.summaryEdited)
        assertTrue(manual.archivedActions.isEmpty())
        assertEquals("自己写", manual.summary)
        attempt(null) { source ->
            assertEquals(failed, source)
            "- 核对：通过"
        }
        assertEquals(listOf(false, true), reports)
        val saved = latest.standaloneMcpTaskRecord(ended.taskId)!!
        assertEquals("- 核对：通过", saved.summary)
        assertFalse(saved.summaryFailed || saved.summaryEdited)
        assertTrue(saved.archivedActions.isEmpty())
    }

    @Test
    fun cancellationAndManualEditsBeforeStartNeverWriteOrReportFailure() = runBlocking {
        val edited = conversation.withMcpTaskRecord(ended.withTaskSummary("手动", edited = true))
        suspend fun attempt(base: Conversation) = summarizeMcpTaskRecord(
            base, ended.taskId, ended,
            generate = { throw CancellationException() },
            save = { fail("unexpected write") }, report = { _, _ -> fail("unexpected report") },
        )
        attempt(edited)
        assertTrue(runCatching { attempt(conversation) }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun lateSuccessAndFailureRespectConcurrentEditAndDeletion() = runBlocking {
        val edited = conversation.withMcpTaskRecord(ended.withTaskSummary("手动", edited = true))
        val deleted = conversation.copy(messageNodes = emptyList())
        for (change in listOf(edited, deleted)) for (success in listOf(true, false)) {
            var latest = conversation
            val result = runCatching {
                summarizeMcpTaskRecord(
                    latest, ended.taskId, ended,
                    generate = {
                        latest = change
                        if (success) "- 核对：通过" else error("offline")
                    },
                    save = { update -> latest = update(latest) },
                    report = { _, _ -> fail("stale report") },
                )
            }
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertEquals(change, latest)
        }
    }

    @Test
    fun suppressesDuplicatesPerWindowAndRetainsLoadingUntilLastWindowExits() = runBlocking {
        val jobs = McpTaskSummaryJobs()
        val first = Uuid.random()
        val second = Uuid.random()
        val release = CompletableDeferred<Unit>()
        val a = async(start = CoroutineStart.UNDISPATCHED) { jobs.runOnce(first, "t") { release.await() } }
        jobs.runOnce(first, "t") { fail("duplicate") }
        val b = async(start = CoroutineStart.UNDISPATCHED) { jobs.runOnce(second, "t") { release.await() } }
        a.cancelAndJoin()
        assertEquals(setOf("t"), jobs.taskIds.value)
        release.complete(Unit)
        assertTrue(b.await().isSuccess)
        assertTrue(jobs.taskIds.value.isEmpty())
        assertTrue(jobs.runOnce(first, "t") { error("offline") }.isFailure)
        assertTrue(jobs.taskIds.value.isEmpty())
        assertTrue(jobs.runOnce(first, "t") {}.isSuccess)
    }

    @Test
    fun removesMemoryOverlapAndRejectsPersistentDuplicates() = runBlocking {
        val memory = MemoryDedupeTarget(false, "路线", emptyList(), "周末固定乘地铁去图书馆")
        val references = known.copy(dedupeTargets = listOf(memory))
        val duplicate = "- 路线：周末固定乘地铁去图书馆"
        var calls = 0
        val clean = compressMcpTask(record, speakers, references) {
            if (++calls == 1) duplicate else "- 构建：通过"
        }
        assertEquals(2, calls)
        assertEquals("- 构建：通过", clean)
        val failure = runCatching { compressMcpTask(record, speakers, references) { duplicate } }
        assertTrue(failure.exceptionOrNull() is IllegalStateException)
    }
}
