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
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticValue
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

    private fun assertFailureReport(success: Boolean, stats: McpTaskSummaryStats, category: String) {
        assertFalse(success)
        val fields = stats.diagnosticFields(success)
        assertEquals(DiagnosticValue.EnumValue(category), fields[DiagnosticField.ERROR_CATEGORY])
        assertEquals(DiagnosticValue.BooleanValue(stats.recompressed), fields[DiagnosticField.TASK_SUMMARY_RECOMPRESSED])
        assertEquals(0, stats.outputLines)
        assertEquals(0, stats.outputChars)
    }

    @Test
    fun automaticFailureRetainsFactsForRetryAndEitherSaveClearsFailure() = runBlocking {
        var latest = conversation
        val reports = mutableListOf<Boolean>()
        suspend fun attempt(expected: McpTaskRecord?, generate: suspend (McpTaskRecord) -> String) {
            summarizeMcpTaskRecord(
                latest, ended.taskId, expected, generate = { source, _ -> generate(source) },
                save = { update -> latest = update(latest) },
                report = { saved, success, _ ->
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
        assertEquals(ended.archivedActions, manual.archivedActions)
        assertEquals("自己写", manual.summary)
        attempt(null) { source ->
            assertEquals(failed, source)
            "- 核对：通过"
        }
        assertEquals(listOf(false, true), reports)
        val saved = latest.standaloneMcpTaskRecord(ended.taskId)!!
        assertEquals("- 核对：通过", saved.summary)
        assertFalse(saved.summaryFailed || saved.summaryEdited)
        assertEquals(ended.archivedActions, saved.archivedActions)
    }

    @Test
    fun cancellationAndManualEditsBeforeStartNeverWriteOrReportFailure() = runBlocking {
        val edited = conversation.withMcpTaskRecord(ended.withTaskSummary("手动", edited = true))
        suspend fun attempt(base: Conversation) = summarizeMcpTaskRecord(
            base, ended.taskId, ended,
            generate = { _, _ -> throw CancellationException() },
            save = { fail("unexpected write") }, report = { _, _, _ -> fail("unexpected report") },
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
            var reports = 0
            val result = runCatching {
                summarizeMcpTaskRecord(
                    latest, ended.taskId, ended,
                    generate = { _, _ ->
                        latest = change
                        if (success) "- 核对：通过" else error("offline")
                    },
                    save = { update -> latest = update(latest) },
                    report = { _, saved, stats ->
                        assertFailureReport(saved, stats, "stale_record")
                        reports++
                    },
                )
            }
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertEquals(1, reports)
            assertEquals(change, latest)
        }
    }

    @Test
    fun failedOrCancelledCommitNeverPublishesReplacementOverHandwrittenSummary() = runBlocking {
        val edited = ended.withTaskSummary("手动记录", edited = true)
        val base = conversation.withMcpTaskRecord(edited)
        for (failure in listOf(IllegalStateException("disk full"), CancellationException("cancel"))) {
            val session = ConversationSession(base.id, base, this) {}
            session.initializeState { base }
            var reports = 0
            val outcome = runCatching {
                summarizeMcpTaskRecord(
                    base, edited.taskId, edited, force = true,
                    generate = { _, _ -> "- 检查：通过" },
                    save = { update ->
                        session.withPersistence {
                            session.commitTaskSummary(edited.taskId, update) { pending ->
                                assertEquals("- 检查：通过", pending.standaloneMcpTaskRecord(edited.taskId)?.summary)
                                assertEquals(base, session.state.value)
                                session.updateState { it.copy(title = "新标题") }
                                throw failure
                            }
                        }
                    },
                    report = { _, success, stats ->
                        assertFailureReport(success, stats, "unknown")
                        reports++
                    },
                )
            }
            assertSame(failure, outcome.exceptionOrNull())
            assertEquals(if (failure is CancellationException) 0 else 1, reports)
            assertEquals(base.copy(title = "新标题"), session.state.value)
        }
    }

    @Test
    fun committedSummaryMergesOnlyIntoTheUnchangedCard() = runBlocking {
        val replacement = ended.withTaskSummary("新摘要", edited = false)
        val edited = conversation.withMcpTaskRecord(ended.withTaskSummary("后来编辑", edited = true))
        val deleted = conversation.copy(messageNodes = emptyList())
        val nextFrame = conversation.withMcpTaskRecord(ended.copy(taskId = "another"))
        for (live in listOf(conversation, nextFrame, edited, deleted)) {
            val session = ConversationSession(conversation.id, conversation, this) {}
            session.initializeState { conversation }
            session.withPersistence {
                session.commitTaskSummary(ended.taskId, { it.withMcpTaskRecord(replacement) }) {
                    session.replaceState(live)
                }
            }
            val result = session.state.value
            assertEquals(live.messageNodes.map { it.id }, result.messageNodes.map { it.id })
            if (live == edited || live == deleted) assertEquals(live, result)
            else assertEquals(replacement, result.standaloneMcpTaskRecord(ended.taskId))
            assertEquals(live.standaloneMcpTaskRecord("another"), result.standaloneMcpTaskRecord("another"))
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
    fun normalizesListsAndJoinsOnlyUnmarkedContinuationLines() = runBlocking {
        val title = "很长的事件名".repeat(13)
        val saved = compressMcpTask(record, speakers, known) {
            """
                <think>推理：不要保存
                未结束</think>【开场阶段】
                # 标题
                ## 中段剧情
                ---
                **任务摘要：**
                过程记忆
                ```markdown
                1. **开始**: 出发
                ***
                * * *
                沿河前进
                2. 普通进展没有冒号
                - $title：中途
                3.14 是记录值
                12:30 到达
                • **结尾**： 已交付
                1、**补充：复查通过**
                * 归档
                ```
            """.trimIndent()
        }
        assertEquals(
            "- 开始：出发 沿河前进\n- 普通进展没有冒号\n- $title：中途 3.14 是记录值 12:30 到达\n" +
                "- 结尾：已交付\n- 补充：复查通过\n- 归档",
            saved,
        )
    }

    private fun materialOf(prompt: String): String =
        prompt.substringAfter("任务材料\n").substringBefore("\n\n参考资料")

    @Test
    fun batchesByInputBudgetAndPassesEveryIntermediateEventToFinalRequest() = runBlocking {
        val byLines = (1..150).map { "短笔记$it" }
        val byChars = (1..90).map { "长笔记$it" + "甲".repeat(95) }
        for (notes in listOf(byLines, byChars)) {
            val source = record.copy(rollingNotes = notes, steps = emptyList())
            val stats = McpTaskSummaryStats()
            val inputs = mutableListOf<String>()
            val segments = mutableListOf<String>()
            var calls = 0
            val saved = compressMcpTask(source, speakers, known, stats = stats) { prompt ->
                calls++
                val material = materialOf(prompt)
                assertTrue(material.length <= 8000 && material.lines().size <= 100)
                if ("本轮是分段提炼" in prompt) {
                    inputs += material.lines().filter { it in notes }
                    val batch = segments.size + 1
                    val segment = (1..26).joinToString("\n") { "- 第${batch}批：进展$it" }
                    segments += segment
                    segment
                } else {
                    assertTrue("本轮是最终整理" in prompt)
                    assertEquals(2, segments.size)
                    segments.forEach { assertTrue(it in material) }
                    "- 全程：已阅读"
                }
            }
            assertEquals(notes, inputs)
            assertEquals(2, stats.batchCount)
            assertEquals(notes.size, stats.inputLines)
            assertFalse(stats.recompressed)
            assertEquals(3, calls)
            assertEquals("- 全程：已阅读", saved)
        }
    }

    @Test
    fun materialWithinNewBudgetNeedsOnlyOneFinalRequest() = runBlocking {
        val notes = (1..80).map { "笔记$it" + "乙".repeat(80) }
        val source = record.copy(rollingNotes = notes, steps = emptyList())
        var calls = 0
        compressMcpTask(source, speakers, known) { prompt ->
            calls++
            assertTrue("本轮是最终整理" in prompt)
            assertTrue(notes.joinToString("\n") in materialOf(prompt))
            "- 全程：通过"
        }
        assertEquals(1, calls)
    }

    @Test
    fun nonShrinkingSegmentsReachOneFinalRequestEvenWithOversizedLines() = runBlocking {
        val source = record.copy(rollingNotes = (1..150).map { "笔记$it" }, steps = emptyList())
        for (lineCount in listOf(65, 1)) {
            val segments = (1..2).map { batch ->
                (1..lineCount).joinToString("\n") { line ->
                    "- 第${batch}批第${line}项：" + "甲".repeat(if (lineCount == 1) 8100 else 85) + "末尾$batch"
                }
            }
            val stats = McpTaskSummaryStats()
            var calls = 0
            val saved = compressMcpTask(source, speakers, known, stats = stats) { prompt ->
                if (++calls <= 2) {
                    assertTrue("本轮是分段提炼" in prompt)
                    segments[calls - 1]
                } else {
                    assertEquals(3, calls)
                    assertTrue("本轮是最终整理" in prompt)
                    val material = materialOf(prompt)
                    segments.forEach { assertTrue(it in material) }
                    assertTrue(material.indexOf(segments.first()) < material.indexOf(segments.last()))
                    "- 全程：保留首尾"
                }
            }
            assertEquals(3, calls)
            assertEquals("- 全程：保留首尾", saved)
            assertFalse(stats.recompressed)
        }
    }

    @Test
    fun oversizedLegacyLineSplitsWithoutBreakingASurrogatePair() = runBlocking {
        val header = "【已有前段记录（供衔接，勿遗漏后段）】\n"
        val previous = "甲".repeat(8000 - header.length - 1) + "🚀" + "乙".repeat(100)
        val legacy = record.copy(summary = previous, rollingNotes = emptyList(), steps = emptyList())
        val parts = mutableListOf<String>()
        val summary = compressMcpTask(legacy, speakers, known, force = true) { prompt ->
            val material = materialOf(prompt)
            if ("本轮是分段提炼" in prompt) {
                assertTrue(material.length <= 8000)
                parts += material.removePrefix(header)
                "- 记录：片段${parts.size}"
            } else {
                assertTrue("片段1" in material && "片段2" in material)
                "- 记录：全程"
            }
        }
        assertEquals(2, parts.size)
        assertFalse(parts.first().last().isHighSurrogate())
        assertFalse(parts.last().first().isLowSurrogate())
        assertEquals(previous, parts.joinToString(""))
        assertEquals("- 记录：全程", summary)
    }

    @Test
    fun forcedLegacyRebuildKeepsLongFinalAndHandwrittenSummariesIntact() = runBlocking {
        val legacy = ended.copy(
            summary = "- 开场：旧卡的开头",
            summaryEdited = true,
            archivedNotes = emptyList(),
            archivedActions = emptyList(),
            rollingNotes = (1..40).map { "笔记${it}条" },
            steps = (1..90).map { record.steps.first().copy(summaryText = "动作${it}次") },
        )
        val finalText = (1..24).joinToString("\n") { "- 第${it}段：" + "甲".repeat(100) }
        val manual = legacy.withTaskSummary("  $finalText  ", edited = true)
        assertEquals(finalText, manual.summary)
        assertTrue(manual.summaryEdited)
        val prompts = mutableListOf<String>()
        var latest = conversation.withMcpTaskRecord(legacy)
        var reports = 0
        summarizeMcpTaskRecord(
            latest, legacy.taskId, legacy, force = true,
            generate = { task, stats ->
                compressMcpTask(task, speakers, known, force = true, stats = stats) { prompt ->
                    prompts += prompt
                    assertFalse("SECRET" in prompt || "RAW LOG" in prompt)
                    if ("本轮是分段提炼" in prompt) "- 片段：批次${prompts.size}" else finalText
                }
            },
            save = { update -> latest = update(latest) },
            report = { saved, success, stats ->
                reports++
                assertTrue(success)
                assertEquals(latest.standaloneMcpTaskRecord(legacy.taskId), saved)
                assertEquals(finalText, saved.summary)
                assertFalse(saved.summaryEdited || saved.summaryFailed || stats.recompressed)
                assertEquals(131, stats.inputLines)
                assertEquals(2, stats.batchCount)
                assertEquals(24, stats.rawLines)
                assertEquals(24, stats.outputLines)
                assertEquals(finalText.length, stats.outputChars)
                assertNull(stats.diagnosticFields(success)[DiagnosticField.ERROR_CATEGORY])
            },
        )
        assertEquals(1, reports)
        assertEquals(3, prompts.size)
        val inputs = prompts.take(2).joinToString("\n") { materialOf(it) }
        assertTrue("- 开场：旧卡的开头" in inputs)
        legacy.rollingNotes.forEach { assertTrue(it in inputs) }
        for (i in 1..90) assertTrue("build：动作${i}次" in inputs)
        assertTrue("本轮是最终整理" in prompts.last())
        assertTrue("批次1" in prompts.last() && "批次2" in prompts.last())
    }

    @Test
    fun forceJoinsOldSummaryAndRemainingFactsAndReportsSavedCounts() = runBlocking {
        val legacy = ended.copy(summary = "- 开场：前情", summaryEdited = true)
        var latest = conversation.withMcpTaskRecord(legacy)
        var reported: McpTaskSummaryStats? = null
        val finalText = "- 开场：进入房间\n- 结尾：准备交付"
        suspend fun organize(force: Boolean, expected: McpTaskRecord) = summarizeMcpTaskRecord(
            latest, legacy.taskId, expected, force = force,
            generate = { task, stats ->
                check(force && task == legacy)
                var count = 0
                compressMcpTask(task, speakers, known, force, stats) { prompt ->
                    assertEquals(1, ++count)
                    val material = materialOf(prompt)
                    assertTrue(material.startsWith("【已有前段记录（供衔接，勿遗漏后段）】\n- 开场：前情"))
                    assertTrue("【阶段笔记（按时间从早到晚）】\n开始验证" in material)
                    assertTrue("【工具动作与发言（按时间从早到晚，带 HH:mm 时间）】\ncheck：核对" in material)
                    assertTrue(Regex("""\d{2}:\d{2} build：构建通过""").containsMatchIn(material))
                    assertTrue(material.indexOf("构建通过") < material.indexOf("准备交付"))
                    assertFalse("SECRET" in prompt || "RAW LOG" in prompt)
                    finalText
                }
            },
            save = { update -> latest = update(latest) },
            report = { saved, success, stats ->
                assertTrue(success)
                assertEquals(latest.standaloneMcpTaskRecord(legacy.taskId), saved)
                reported = stats
            },
        )
        organize(false, legacy)
        organize(true, legacy.copy(summary = "过期的确认"))
        assertNull(reported)
        assertEquals(legacy, latest.standaloneMcpTaskRecord(legacy.taskId))
        organize(true, legacy)
        val saved = checkNotNull(latest.standaloneMcpTaskRecord(legacy.taskId))
        assertFalse(saved.summaryEdited || saved.summaryFailed)
        assertEquals(finalText, saved.summary)
        assertEquals(legacy.archivedActions, saved.archivedActions)
        with(checkNotNull(reported)) {
            assertEquals(5, inputLines)
            assertEquals(1, batchCount)
            assertEquals(2, rawLines)
            assertEquals(2, outputLines)
            assertEquals(finalText.length, outputChars)
            assertFalse(recompressed)
        }
    }

    @Test
    fun failedRebuildLeavesEditsAndArchiveIntactAndDoesNotCountOldOutput() = runBlocking {
        val task = ended.copy(summary = "手动记忆", summaryEdited = true, archivedNotes = listOf("最早记录"))
        var latest = conversation.withMcpTaskRecord(task)
        var reports = 0
        val failed = runCatching {
            summarizeMcpTaskRecord(latest, task.taskId, task, force = true,
                generate = { source, stats ->
                    compressMcpTask(source, speakers, known, true, stats) {
                        assertFalse("手动记忆" in it)
                        "<think>不应保存</think>\n【开场阶段】\n# 标题\n```\n***\n```"
                    }
                },
                save = { update -> latest = update(latest) },
                report = { saved, success, stats ->
                    reports++
                    assertFailureReport(success, stats, "empty_output")
                    assertFalse(stats.recompressed)
                    assertEquals(task.copy(summaryFailed = true), saved)
                },
            )
        }
        assertTrue(failed.exceptionOrNull() is IllegalStateException)
        assertEquals(1, reports)
        assertEquals(task.copy(summaryFailed = true), latest.standaloneMcpTaskRecord(task.taskId))
    }

    @Test
    fun activeTaskCannotBeForcedAndOnlyRecentCompactArchivesSurviveSave() = runBlocking {
        val active = conversation.withMcpTaskRecord(record)
        summarizeMcpTaskRecord(active, record.taskId, expected = null, force = true,
            generate = { _, _ -> error("active generation") },
            save = { fail("active write") }, report = { _, _, _ -> fail("active report") })
        val notes = (1..350).map { "原始进展$it" }
        val actions = (1..351).map { "动作$it" }
        for (edited in listOf(true, false)) {
            val saved = ended.copy(archivedNotes = notes, archivedActions = actions)
                .withTaskSummary("整理好了", edited)
            assertEquals(notes.takeLast(300), saved.archivedNotes)
            assertEquals(actions.takeLast(300), saved.archivedActions)
        }
    }

    @Test
    fun archivedFactsKeepLongerTextWithoutSplittingSurrogatePairs() {
        val saved = ended.copy(
            archivedNotes = listOf("甲".repeat(198) + "🚀乙"),
            archivedActions = listOf("动作".repeat(180), "甲".repeat(358) + "🚀乙"),
        ).withTaskSummary("整理好了", edited = false)
        assertEquals(listOf("甲".repeat(198) + "…"), saved.archivedNotes)
        assertEquals(listOf("动作".repeat(180), "甲".repeat(358) + "…"), saved.archivedActions)
    }

    private suspend fun failedCompressionCalls(
        category: String,
        task: McpTaskRecord = ended,
        references: CompressionKnownContextData = known,
        recompressed: Boolean = false,
        generate: () -> String?,
    ): Int {
        var latest = conversation.withMcpTaskRecord(task)
        var reports = 0
        var calls = 0
        val failure = runCatching {
            summarizeMcpTaskRecord(
                latest, task.taskId, task,
                generate = { source, stats ->
                    compressMcpTask(source, speakers, references, stats = stats) {
                        calls++
                        generate()
                    }
                },
                save = { update -> latest = update(latest) },
                report = { saved, success, stats ->
                    assertFailureReport(success, stats, category)
                    assertEquals(recompressed, stats.recompressed)
                    assertEquals(task.copy(summaryFailed = true), saved)
                    assertEquals(saved, latest.standaloneMcpTaskRecord(task.taskId))
                    reports++
                },
            )
        }.exceptionOrNull()
        assertTrue(failure.toString(), failure is IllegalStateException)
        assertEquals(1, reports)
        return calls
    }

    private val retrySource = ended.copy(
        rollingNotes = (1..70).map { "笔记${it}条" + "甲".repeat(90) },
        steps = emptyList(),
        archivedActions = emptyList(),
    )

    @Test
    fun reportsEmptyMaterialEmptyOutputAndProviderErrorsWithoutRetrying() = runBlocking {
        val empty = retrySource.copy(rollingNotes = emptyList())
        assertEquals(0, failedCompressionCalls("empty_material", empty) { error("empty request") })
        assertEquals(1, failedCompressionCalls("empty_output") { null })
        assertEquals(1, failedCompressionCalls("empty_output") { "***" })
        assertEquals(1, failedCompressionCalls("provider_error", retrySource) { error("offline") })
    }

    @Test
    fun contextRetryKeepsSingleFactWithItsLabelAndStopsIfMergeDoesNotShrink() = runBlocking {
        val source = retrySource.copy(rollingNotes = listOf("开头" + "甲".repeat(80) + "结局"))
        val fragments = mutableListOf<String>()
        var finals = 0
        val stats = McpTaskSummaryStats()
        val failure = runCatching {
            compressMcpTask(source, speakers, known, stats = stats) { prompt ->
                if ("本轮是最终整理" in prompt) {
                    assertTrue(++finals <= 2)
                    error("maximum context length exceeded")
                }
                val lines = materialOf(prompt).lines()
                assertEquals("【阶段笔记（按时间从早到晚）】", lines.first())
                fragments += lines[1]
                "- 提炼：" + lines[1].repeat(2)
            }
        }
        assertTrue(failure.exceptionOrNull() is IllegalStateException)
        assertEquals(2, finals)
        assertEquals(source.rollingNotes.single(), fragments.joinToString(""))
        assertFailureReport(false, stats, "context_limit")
    }

    @Test
    fun contextLimitRetriesSmallerBatchesAndReportsPersistentLimit() = runBlocking {
        val stats = McpTaskSummaryStats()
        val fragments = mutableListOf<String>()
        var calls = 0
        val summary = compressMcpTask(retrySource, speakers, known, stats = stats) { prompt ->
            val material = materialOf(prompt)
            if (++calls == 1) {
                assertTrue("笔记1条" in material && "笔记70条" in material)
                error("maximum context length exceeded")
            }
            if ("本轮是分段提炼" in prompt) {
                assertFalse("笔记1条" in material && "笔记70条" in material)
                fragments += material
                "- 片段：小批次${fragments.size}"
            } else {
                assertTrue("本轮是最终整理" in prompt)
                assertTrue(fragments.size >= 2)
                for (i in 1..fragments.size) assertTrue("小批次$i" in material)
                "- 完成：恢复成功"
            }
        }
        assertEquals("- 完成：恢复成功", summary)
        assertTrue(stats.recompressed)
        val retried = fragments.joinToString("\n")
        retrySource.rollingNotes.forEach { assertTrue(it in retried) }
        val attempts = failedCompressionCalls("context_limit", retrySource, recompressed = true) {
            error("maximum context length exceeded")
        }
        assertTrue(attempts > 1)
    }

    @Test
    fun removesMemoryOverlapAndRejectsPersistentDuplicates() = runBlocking {
        val memory = MemoryDedupeTarget(false, "路线", emptyList(), "周末固定乘地铁去图书馆")
        val references = known.copy(dedupeTargets = listOf(memory))
        val duplicate = "- 路线：周末固定乘地铁去图书馆"
        var calls = 0
        val stats = McpTaskSummaryStats()
        val clean = compressMcpTask(record, speakers, references, stats = stats) {
            if (++calls == 1) duplicate else "- 构建：通过"
        }
        assertEquals(2, calls)
        assertEquals("- 构建：通过", clean)
        assertTrue(stats.recompressed)
        val attempts = failedCompressionCalls("memory_overlap", references = references, recompressed = true) {
            duplicate
        }
        assertEquals(2, attempts)
    }
}
