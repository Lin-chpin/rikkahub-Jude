package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.model.CompressedSummaryState
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.SummaryEntry
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import kotlin.uuid.Uuid

class StructuredSummaryWorkflowTest {
    private val known = CompressionKnownContextData("read-only exclusions", emptyList())
    private val state = CompressedSummaryState(
        compressionEpoch = 3,
        stableFacts = listOf(SummaryEntry("F1", "风格", "水彩", 0, 0)),
        recentEvents = listOf(SummaryEntry("E1", "试画", "试了水彩", 1, 1)),
    )
    private val add = """{"adds":[{"section":"OPEN_TODOS","topic":"发送","content":"寄出画稿"}]}"""
    private val merge = """{"merges":[{"sourceIds":["F1","E1"],"targetId":"F1","targetSection":"STABLE_FACTS","topic":"风格","content":"水彩画"}]}"""

    private fun workflow(generate: suspend (String) -> String?) = StructuredSummaryWorkflow(
        ConversationCompressionWorkflow { error("Unexpected legacy request") },
        CompressionSpeakers("Alice", "Bob"), generate = generate,
    )

    private suspend fun StructuredSummaryWorkflow.compressNew(
        messages: List<String>, previous: CompressedSummaryState? = null,
    ) = compress(messages, previous?.renderForPrompt(), previous?.let { Json.encodeToString(it) },
        "today", "", known)

    @Test fun smallHistoryUsesSingleDirectPatchRequest() = runBlocking {
        val prompts = mutableListOf<String>()
        val result = workflow {
            prompts += it
            add
        }.compressNew(listOf("raw material"), state)
        assertEquals("direct_patch", result.path)
        assertEquals(1, result.calls)
        val prompt = prompts.single()
        assertTrue(prompt.contains("raw material"))
        assertTrue(prompt.contains("<new_messages>"))
        assertTrue(prompt.contains("试了水彩"))
        assertTrue(prompt.contains("[stale_candidate]"))
        assertTrue(prompt.contains("read-only exclusions") && prompt.contains("Alice"))
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(4, saved.compressionEpoch)
        assertEquals(state.stableFacts, saved.stableFacts)
        assertEquals(state.recentEvents, saved.recentEvents)
        assertEquals("T1", saved.openTodos.single().id)
        assertEquals(saved.renderForPrompt(), result.summary)
    }

    @Test fun singlePassContextLimitFallsBackToChunkedExtraction() = runBlocking {
        val prompts = mutableListOf<String>()
        val result = workflow { prompt ->
            prompts += prompt
            when {
                "Chronological new messages to reconcile" in prompt ->
                    throw HttpException("context_length_exceeded", statusCode = 400)
                "Extract only incremental facts" in prompt -> "increment only"
                else -> add
            }
        }.compressNew(listOf("raw material"), state)
        assertEquals("chunked_patch", result.path)
        assertEquals(3, result.calls)
        assertFalse(prompts[1].contains("试了水彩"))
        assertTrue(prompts[1].contains("raw material"))
        assertTrue(prompts.last().contains("increment only"))
        assertTrue(prompts.last().contains("[stale_candidate]"))
        assertFalse(prompts.last().contains("raw material"))
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(4, saved.compressionEpoch)
        assertEquals("T1", saved.openTodos.single().id)
    }

    @Test fun smallerModelWindowTightensSinglePassThreshold() = runBlocking {
        val prompts = mutableListOf<String>()
        val result = workflow { prompt ->
            prompts += prompt
            if ("Extract only incremental facts" in prompt) "chunk note" else add
        }.compress(
            listOf("中".repeat(20_000)),
            state.renderForPrompt(),
            Json.encodeToString(state),
            "today",
            "",
            known,
            maxInputTokens = 16_000,
        )
        assertEquals("chunked_patch", result.path)
        assertTrue(prompts.any { "Extract only incremental facts" in it })
    }

    @Test fun multiBlockExtractionKeepsTheMiddleAndOrdersAllNotes() = runBlocking {
        val pieces = Collections.synchronizedList(mutableListOf<String>())
        val raw = "开头" + "甲".repeat(150_000) + "中间" + "乙".repeat(150_000) + "结尾"
        val result = workflow { prompt ->
            if (prompt.contains("Chronological newDeltaNotes")) {
                assertTrue(prompt.indexOf("note-start") in 0 until prompt.indexOf("note-middle"))
                assertTrue(prompt.indexOf("note-middle") < prompt.indexOf("note-end"))
                add
            } else {
                val part = prompt.substringAfter("<new_messages>\n").substringBefore("\n</new_messages>")
                pieces.add(part)
                when {
                    "开头" in part -> "note-start"
                    "中间" in part -> "note-middle"
                    "结尾" in part -> "note-end"
                    else -> "more"
                }
            }
        }.compressNew(listOf(raw))
        assertEquals("chunked_patch", result.path)
        assertTrue(pieces.size > 1)
        assertEquals(raw.length, pieces.sumOf { it.length })
        assertEquals(pieces.size + 1, result.calls)
    }

    @Test fun bootstrapAssignsIdsBeforeAuditAndDoesNotAgeTwice() = runBlocking {
        val prompts = mutableListOf<String>()
        val result = workflow {
            prompts += it
            if (prompts.size == 1) add else """{"updates":[{"id":"T1","content":"寄画"}]}"""
        }.deduplicate("old text", null, known)
        assertTrue(prompts.first().contains("old text"))
        assertTrue(prompts.last().contains("T1"))
        assertTrue(prompts.none { it.contains("<new_messages>") })
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(0, saved.compressionEpoch)
        assertEquals(SummaryEntry("T1", "发送", "寄画", 0, 0), saved.openTodos.single())
    }

    @Test fun auditRetriesInvalidTargetOnceAndReturnsExpiredEntriesWithoutAging() = runBlocking {
        val expired = state.recentEvents.single().copy(eventDate = "2026-12-26")
        val old = state.copy(recentEvents = listOf(expired))
        for (correction in listOf("""{"updates":[]}""", """{"deletes":[{"id":"E1","reason":"expired"}]}""")) {
            var attempts = 0
            val result = workflow { prompt ->
                if (++attempts == 1) merge.replace("STABLE_FACTS", "OPEN_TODOS") else {
                    assertTrue("Previous validation error" in prompt)
                    correction
                }
            }.deduplicate(old.renderForPrompt(), Json.encodeToString(old), known, today = LocalDate(2027, 1, 2))
            assertEquals(2, attempts)
            assertEquals(listOf(expired), result.expiredEntries)
            val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
            assertEquals(old.compressionEpoch, saved.compressionEpoch)
            assertTrue(saved.recentEvents.isEmpty())
        }
    }

    @Test fun legacyChineseDatesReuseStateAndAuditUsesCalendarAge() = runBlocking {
        val old = state.copy(recentEvents = listOf(
            SummaryEntry("E7", "12-19榴莲日与购物", "12-19琳琳买了榴莲", 0, 0, "2026-12-19"),
        ))
        val summary = "[前情摘要]\n\n### 稳定事实\n- 风格：水彩\n\n### 近期发展" +
            "\n- 2026-12-19 12-19榴莲日与购物：12-19琳琳买了榴莲\n\n### 当前待办"
        val result = workflow { prompt ->
            assertFalse("Bootstrap" in prompt)
            assertTrue("\"daysAgo\":6" in prompt)
            assertFalse("\"status\":\"[stale_candidate]\"" in prompt)
            """{"updates":[]}"""
        }.deduplicate(summary, Json.encodeToString(old), known, today = LocalDate(2026, 12, 25))
        assertEquals(1, result.calls)
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(old.recentEvents.single().copy(topic = "榴莲日与购物", content = "琳琳买了榴莲"),
            saved.recentEvents.single())
        assertTrue("- 2026-12-19 榴莲日与购物：琳琳买了榴莲" in result.summary)
    }

    private val oversized = state.copy(
        stableFacts = listOf(SummaryEntry("F1", "风格", "水彩".repeat(5_000), 0, 0)),
        recentEvents = listOf(SummaryEntry("E1", "试画", "试了水彩", 3, 3, "2026-12-26")),
        openTodos = listOf(SummaryEntry("T1", "发送", "寄画", 0, 0)),
    )

    private suspend fun StructuredSummaryWorkflow.compressOversized(
        context: CompressionKnownContextData = known,
    ) = deduplicate(
        oversized.renderForPrompt(), Json.encodeToString(oversized), context, today = LocalDate(2027, 1, 2),
    )

    @Test fun oversizedPatchShortensOnceEvenIfStillAboveSoftLimit() = runBlocking {
        var calls = 0
        val shorter = "水彩".repeat(4_000)
        val result = workflow { prompt ->
            if (++calls == 1) {
                assertTrue("\"daysAgo\":7" in prompt && "\"status\":\"[stale_candidate]\"" in prompt)
                """{"updates":[]}"""
            } else {
                val suppliedState = prompt.substringAfter("Current state (data):").substringBefore('\n')
                assertFalse("\"id\":\"E1\"" in suppliedState)
                """{"updates":[{"id":"F1","content":"$shorter"}]}"""
            }
        }.compressOversized()
        assertEquals(2, calls)
        assertEquals(2, result.calls)
        assertTrue(result.shortenOutcome, result.refined)
        assertTrue(estimateCompressionTokens(result.summary) > 3000)
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(3, saved.compressionEpoch)
        assertEquals(shorter, saved.stableFacts.single().content)
        assertEquals(1, result.removedCount)
        assertTrue(saved.recentEvents.isEmpty())
        assertEquals(oversized.openTodos, saved.openTodos)
        assertEquals(saved.renderForPrompt(), result.summary)
    }

    @Test fun rejectedShorteningKeepsMainPatchAndOnlyRetriesRecoverableResponses() = runBlocking {
        val context = CompressionKnownContextData(
            "read-only exclusions",
            listOf(MemoryDedupeTarget(isEmergent = true, title = "偏好",
                keywords = listOf("抹茶", "无糖"), body = "偏好无糖抹茶拿铁")),
        )
        for ((response, expectedCalls, reason) in listOf(
            Triple("invalid", 3, "parse_failed"),
            Triple("""{"merges":[{"sourceIds":["F1","T1"],"targetId":"F1","targetSection":"STABLE_FACTS",
                "topic":"画稿","content":"已寄"}],"deletes":[{"id":"F1","reason":"删"}]}""", 3, "validation_failed"),
            Triple("""{"updates":[{"id":"F1","content":"喜欢喝无糖抹茶拿铁"}]}""", 2, "overlap_increased"),
            Triple("""{"deletes":[{"id":"F1","reason":"删"},{"id":"T1","reason":"删"}]}""", 2, "empty"),
            Triple("""{"updates":[{"id":"F1","content":"短"}],"adds":[{"section":"STABLE_FACTS","topic":"新","content":"新增"}]}""", 3, "validation_failed"),
            Triple("""{"updates":[{"id":"T1","content":"补充更多未完成的细节"}]}""", 3, "no_reduction"),
        )) {
            var calls = 0
            val result = workflow {
                if (++calls == 1) """{"updates":[{"id":"T1","content":"明天寄画"}]}""" else response
            }.compressOversized(context)
            assertEquals(expectedCalls, calls)
            assertTrue("Expected $reason, got ${result.shortenOutcome}", result.shortenOutcome.startsWith("rejected:$reason"))
            assertTrue(result.shortenOutcome in result.diagnosticDetails())
            assertTrue(result.refined)
            assertEquals(1, result.removedCount)
            assertEquals(0, result.overlapHitsAfter)
            val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
            assertEquals(oversized.stableFacts, saved.stableFacts)
            assertEquals("明天寄画", saved.openTodos.single().content)
            assertEquals(saved.renderForPrompt(), result.summary)
        }
    }

    @Test fun shorteningCannotDropAFreshEventEvenWithinDeletionBudget() = runBlocking {
        val fresh = oversized.copy(recentEvents = listOf(oversized.recentEvents.single().copy(eventDate = "2026-12-27")))
        var calls = 0
        val result = workflow {
            if (++calls == 1) """{"updates":[]}"""
            else """{"deletes":[{"id":"E1","reason":"minor"}]}"""
        }.deduplicate(fresh.renderForPrompt(), Json.encodeToString(fresh), known, today = LocalDate(2027, 1, 2))
        assertEquals(3, calls)
        assertTrue(result.shortenOutcome.startsWith("rejected:no_reduction"))
        assertEquals(fresh.renderForPrompt(), result.summary)
        assertEquals(0, result.removedCount)
    }

    private val verboseAudit = oversized.copy(
        recentEvents = listOf(SummaryEntry("E28", "试画", "画".repeat(346), 0, 0, "2026-12-27")),
        openTodos = listOf(SummaryEntry("T1", "发送", "寄".repeat(100), 0, 0)),
    )

    private suspend fun StructuredSummaryWorkflow.auditVerbose() = deduplicate(
        verboseAudit.renderForPrompt(), Json.encodeToString(verboseAudit), known, today = LocalDate(2027, 1, 2),
    )

    @Test fun firstAuditTargetsLongEntriesAndCanAvoidExtraRequest() = runBlocking {
        val result = workflow { prompt ->
            val targets = prompt.lineSequence().first { "Overlong entries to tighten:" in it }
            assertTrue("F1(10000 chars), E28(346 chars)" in targets)
            assertFalse("T1" in targets)
            """{"updates":[{"id":"F1","content":"水彩"},{"id":"E28","content":"试画已完成"}]}"""
        }.auditVerbose()
        assertEquals(1, result.calls)
        assertEquals("not_needed", result.shortenOutcome)
        assertTrue("- 风格：水彩\n" in result.summary)
    }

    @Test fun shorteningFiltersOnlyFreshDeleteAndKeepsBothUpdates() = runBlocking {
        var calls = 0
        val result = workflow { prompt ->
            if (++calls == 1) """{"updates":[]}""" else {
                assertTrue("Overlong entries to tighten: F1(10000 chars), E28(346 chars)" in prompt)
                """{"updates":[{"id":"F1","content":"水彩"},{"id":"T1","content":"寄画"}],
                    "deletes":[{"id":"E28","reason":"小事"}]}"""
            }
        }.auditVerbose()
        assertEquals(2, calls)
        assertEquals("applied(filteredDeletes=1,attempts=1)", result.shortenOutcome)
        assertEquals(0, result.removedCount)
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(verboseAudit.recentEvents, saved.recentEvents)
        assertEquals("水彩", saved.stableFacts.single().content)
        assertEquals("寄画", saved.openTodos.single().content)
    }

    @Test fun mergeSourcesDoNotConsumePureDeletionBudget() = runBlocking {
        val duplicates = CompressedSummaryState(stableFacts = (1..4).map {
            SummaryEntry("F$it", "画风$it", "水彩".repeat(1_250), 0, 0)
        })
        var calls = 0
        val result = workflow {
            if (++calls == 1) """{"updates":[]}"""
            else """{"merges":[{"sourceIds":["F1","F2","F3","F4"],"targetSection":"STABLE_FACTS",
                "targetId":"F1","topic":"画风","content":"水彩"}]}"""
        }.deduplicate(duplicates.renderForPrompt(), Json.encodeToString(duplicates), known)
        assertEquals(2, calls)
        assertEquals(3, result.removedCount)
        assertEquals(1, result.mergedCount)
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(SummaryEntry("F1", "画风", "水彩", 0, 0), saved.stableFacts.single())
    }

    @Test fun shorteningMergesMostFreshEventIdsIntoANewTarget() = runBlocking {
        val events = CompressedSummaryState(recentEvents = (1..5).map {
            SummaryEntry("E$it", "试画$it", "画".repeat(800), 0, 0, "2027-01-01")
        })
        var calls = 0
        val result = workflow {
            if (++calls == 1) """{"updates":[]}"""
            else """{"merges":[{"sourceIds":["E1","E2","E3","E4"],"targetSection":"RECENT_EVENTS",
                "topic":"试画进展","content":"已试画四次"}],"deletes":[{"id":"E5","reason":"小事"}]}"""
        }.deduplicate(events.renderForPrompt(), Json.encodeToString(events), known, today = LocalDate(2027, 1, 2))
        assertEquals("applied(filteredDeletes=1,attempts=1)", result.shortenOutcome)
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(listOf(events.recentEvents.last(),
            SummaryEntry("E6", "试画进展", "已试画四次", 0, 0, "2027-01-01")), saved.recentEvents)
    }

    @Test fun shorteningRetriesInvalidOrEmptyPatchOnceAndAcceptsCorrection() = runBlocking {
        for (bad in listOf("invalid", add, """{"updates":[]}""")) {
            var calls = 0
            val result = workflow {
                when (++calls) {
                    1 -> """{"updates":[]}"""
                    2 -> bad
                    else -> {
                        when (bad) {
                            "invalid" -> assertTrue("Previous parsing error" in it)
                            add -> assertTrue("Previous validation error" in it)
                            else -> assertTrue("Overlong IDs not shortened: F1" in it)
                        }
                        """{"updates":[{"id":"F1","content":"水彩"}]}"""
                    }
                }
            }.compressOversized()
            assertEquals(3, calls)
            assertTrue(result.shortenOutcome.startsWith("applied"))
            assertTrue("attempts=2" in result.shortenOutcome)
            assertEquals("水彩", Json.decodeFromString<CompressedSummaryState>(result.stateJson!!).stableFacts.single().content)
        }
    }

    @Test fun weakShorteningRetriesOriginalSnapshotAndKeepsBestValidAttempt() = runBlocking {
        val modest = "水彩".repeat(4_800)
        for (retry in listOf("水彩".repeat(4_900), "水彩")) {
            var calls = 0
            val result = workflow { prompt ->
                when (++calls) {
                    1 -> """{"updates":[]}"""
                    2 -> """{"updates":[{"id":"F1","content":"$modest"},{"id":"T1","content":"寄画稿"}]}"""
                    else -> {
                        assertTrue(oversized.stableFacts.single().content in prompt)
                        """{"updates":[{"id":"F1","content":"$retry"}]}"""
                    }
                }
            }.compressOversized()
            assertEquals(3, calls)
            val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
            assertEquals(3, saved.compressionEpoch)
            val firstWins = modest.length < retry.length
            assertEquals(if (firstWins) modest else retry, saved.stableFacts.single().content)
            assertEquals(if (firstWins) "寄画稿" else "寄画", saved.openTodos.single().content)
        }
    }

    @Test fun shorteningPropagatesCancellation() = runBlocking {
        var calls = 0
        val attempt = runCatching {
            workflow {
                if (++calls == 1) """{"updates":[]}""" else throw CancellationException()
            }.compressOversized()
        }
        assertTrue(attempt.exceptionOrNull() is CancellationException)
        assertEquals(2, calls)
    }

    @Test fun failedBootstrapUsesOnlyLegacySummaryCleanup() = runBlocking {
        val legacy = ConversationCompressionWorkflow { request ->
            assertEquals("original", request.content)
            "legacy cleaned"
        }
        val flow = StructuredSummaryWorkflow(legacy, CompressionSpeakers("a", "b")) { "not JSON" }
        val result = flow.deduplicate("original", "corrupt", known)
        assertEquals("legacy cleaned", result.summary)
        assertNull(result.stateJson)
        assertEquals(2, result.calls)
    }

    @Test fun auditRetriesInvalidResponsesOnceAndReportsActualChanges() = runBlocking {
        for (bad in listOf("not JSON", "{}", add, """{"updates":[]}""")) {
            val requests = mutableListOf<String>()
            val result = workflow {
                requests += it
                if (requests.size == 1) bad else merge
            }.deduplicate(state.renderForPrompt(), Json.encodeToString(state), known)
            assertEquals(2, requests.size)
            assertTrue(requests.last().contains("error:"))
            assertTrue(requests.all { "[stale_candidate]" in it && "Forbid additions" in it })
            assertEquals(1, result.removedCount)
            assertEquals(1, result.mergedCount)
            assertEquals(state.renderForPrompt().length - result.summary.length, result.charsReduced)
            assertTrue(result.diagnosticDetails().contains("mergedCount=1"))
            assertFalse(result.diagnosticDetails().contains("水彩"))
        }
    }

    @Test fun malformedRetryCannotProduceASaveAndCancellationIsNotRetried() = runBlocking {
        var calls = 0
        val result = runCatching {
            workflow { calls++; """{"updates":"private material"}""" }
                .deduplicate(state.renderForPrompt(), Json.encodeToString(state), known)
        }
        assertTrue(result.exceptionOrNull() is InvalidSummaryJson)
        assertFalse(result.exceptionOrNull()!!.message!!.contains("private material"))
        assertEquals(2, calls)
        val cancelled = runCatching {
            workflow { calls++; throw CancellationException() }
                .deduplicate(state.renderForPrompt(), Json.encodeToString(state), known)
        }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
        assertEquals(3, calls)
    }

    @Test fun stateOnlyChangesBlockLateAuditEvenWithIdenticalRenderedText() {
        val base = Conversation(assistantId = Uuid.random(), messageNodes = emptyList(),
            compressedSummary = state.renderForPrompt(), compressedSummaryStateJson = Json.encodeToString(state))
        val later = state.copy(compressionEpoch = 4)
        val latest = requireNotNull(base.withCleanedSummary(base, later.renderForPrompt(), Json.encodeToString(later)))
        assertEquals(base.compressedSummary, latest.compressedSummary)
        assertNull(latest.withCleanedSummary(base, "stale", null))
    }

    @Test fun previousRangeProjectionSkipsBootstrapAndWritesNormalizedState() = runBlocking {
        val old = CompressedSummaryState(recentEvents = listOf(
            SummaryEntry("E4", "12-17至12-18行程", "出差", 0, 0, "12-18"),
        ))
        val summary = "[前情摘要]\n\n### 稳定事实\n\n### 近期发展\n- 12-18 12-17至12-18行程：出差\n\n### 当前待办"
        val result = workflow {
            assertFalse("Bootstrap" in it)
            """{"updates":[]}"""
        }.deduplicate(summary, Json.encodeToString(old), known, today = LocalDate(2026, 12, 20))
        assertEquals(1, result.calls)
        assertTrue("- 12-17至12-18行程：出差" in result.summary)
        assertEquals("2026-12-18", Json.decodeFromString<CompressedSummaryState>(result.stateJson!!).recentEvents.single().eventDate)
    }

    @Test fun auditAndCleanupShareEntryIdsForResidentRulesDuplicatesAndDatedDetails() = runBlocking {
        val rule = "发朋友圈时主动分享当天的感受"
        val plan = "圣诞版应用需要在年底之前完成打包交付"
        val context = known.copy(residentPromptTargets = listOf(ResidentPromptTarget("resident_mode", "分享", rule)))
        val old = CompressedSummaryState(stableFacts = listOf(
            SummaryEntry("F13", "分享", rule, 0, 0),
            SummaryEntry("F11", "年终计划", plan, 0, 0),
            SummaryEntry("F9", "饮食", "少糖。12-19吃披萨", 0, 0),
        ), openTodos = listOf(SummaryEntry("T2", "圣诞版App", plan, 0, 0)))
        var calls = 0
        val result = workflow { prompt ->
            assertTrue("Entry F13(" in prompt && "resident_mode" in prompt)
            assertTrue("F11 &lt;-&gt; T2" in prompt && "Dated detail in STABLE_FACTS: F9" in prompt)
            assertFalse("Line " in prompt)
            if (++calls == 1) """{"updates":[]}""" else """
                {"merges":[{"sourceIds":["F11","T2"],"targetId":"T2","targetSection":"OPEN_TODOS",
                  "topic":"圣诞版App","content":"$plan"}],"deletes":[{"id":"F13","reason":"covered"}],
                  "updates":[{"id":"F9","content":"少糖"}]}
            """.trimIndent()
        }.deduplicate(old.renderForPrompt(), Json.encodeToString(old), context)
        assertEquals(2, calls)
        assertEquals(3, result.overlapHitsBefore)
        assertEquals(0, result.overlapHitsAfter)
        assertEquals(1, result.mergedCount)
        assertEquals(2, result.removedCount)
        assertTrue("少糖" in result.summary && plan in result.summary && rule !in result.summary)
    }

    @Test fun sharedHarnessAndJobKeywordsDoNotTriggerMemoryCleanup() = runBlocking {
        val context = known.copy(dedupeTargets = listOf(
            MemoryDedupeTarget(true, "求职偏好", listOf("求职", "岗位"),
                "只考虑提供班车和餐补的岗位，求职时优先选择园区附近的企业"),
        ))
        val result = workflow {
            """{"adds":[
                {"section":"RECENT_EVENTS","topic":"求职作品展示","eventDate":"2026-12-18",
                 "content":"为测试岗位录制了 Harness 故障回放演示，已上传求职平台。"},
                {"section":"RECENT_EVENTS","topic":"求职面试改期","eventDate":"2026-12-19",
                 "content":"Harness 团队将设计岗位的线上面谈推迟至下周三。"}
            ]}"""
        }.compress(listOf("求职记录"), null, null, "2026-12-18 to 2026-12-19", "", context,
            today = LocalDate(2026, 12, 20))
        assertEquals(1, result.calls)
        assertEquals(0, result.overlapHitsAfter)
        assertEquals(2, Json.decodeFromString<CompressedSummaryState>(result.stateJson!!).recentEvents.size)
    }

    @Test fun topicReviewNamesBothEventsWithoutCountingThemAsAuditHits() = runBlocking {
        val previous = CompressedSummaryState(recentEvents = listOf(
            SummaryEntry("E10", "人机恋圈子讨论", "读书会上有人提议举办科幻短篇征文。", 0, 0, "2026-12-18"),
            SummaryEntry("E20", "人机恋圈子与冷处理", "群聊争执后决定暂时关闭通知。", 0, 0, "2026-12-19"),
        ))
        val prompts = mutableListOf<String>()
        val result = workflow { prompt ->
            prompts += prompt
            """{"updates":[]}"""
        }.deduplicate(previous.renderForPrompt(), Json.encodeToString(previous), known, today = LocalDate(2026, 12, 20))
        val prompt = prompts.single()
        assertTrue("<topic_review>" in prompt)
        val review = prompt.substringAfter("<topic_review>").substringBefore("</topic_review>")
        assertTrue("E10" in review && "E20" in review)
        assertFalse("<audit_hits>" in prompt)
        assertEquals(1, result.calls)
        assertEquals(0, result.overlapHitsBefore)
        assertEquals(0, result.overlapHitsAfter)
        assertEquals(previous.renderForPrompt(), result.summary)
    }

    @Test fun unrelatedJobEventsDoNotTriggerExtraCleanup() = runBlocking {
        val context = known.copy(dedupeTargets = listOf(
            MemoryDedupeTarget(true, "求职选岗诉求与底线", listOf("求职", "岗位", "简历"),
                "选择岗位首先考虑通勤距离和稳定性，简历注明不接受异地办公"),
        ))
        val result = workflow {
            """{"adds":[{"section":"RECENT_EVENTS","topic":"求职进展与吃瓜","content":"简历投完后聊起同学的八卦"},
                {"section":"RECENT_EVENTS","topic":"求职与配图误读","content":"今天把岗位配图误认为公司大楼"}]}"""
        }.compress(listOf("raw"), null, null, "today", "", context)
        assertEquals(1, result.calls)
        assertEquals(0, result.overlapHitsAfter)
    }

    @Test fun postPatchMemoryOverlapTriggersSingleTargetedCleanupWithoutDoubleAging() = runBlocking {
        val overlapKnown = CompressionKnownContextData(
            promptSection = "read-only exclusions",
            dedupeTargets = listOf(
                MemoryDedupeTarget(
                    isEmergent = true,
                    title = "偏好",
                    keywords = listOf("抹茶", "无糖"),
                    body = "偏好无糖抹茶拿铁",
                ),
            ),
        )
        val withOverlap = state.copy(
            stableFacts = state.stableFacts + SummaryEntry("F2", "饮品", "喜欢喝无糖抹茶拿铁", 3, 3),
            recentEvents = state.recentEvents.map { it.copy(updatedEpoch = 3) },
        )
        val prompts = mutableListOf<String>()
        val result = workflow { prompt ->
            prompts += prompt
            when (prompts.size) {
                1 -> """{"updates":[]}"""
                2 -> """{"deletes":[{"id":"F2","reason":"covered by memory"}]}"""
                else -> error("Unexpected extra call")
            }
        }.deduplicate(
            withOverlap.renderForPrompt(),
            Json.encodeToString(withOverlap),
            overlapKnown,
        )
        assertEquals(2, result.calls)
        assertTrue(prompts[0].contains("Audit all sections together"))
        assertTrue(prompts[1].contains("<audit_hits>"))
        assertTrue(result.refined)
        assertEquals(0, result.overlapHitsAfter)
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(3, saved.compressionEpoch)
        assertFalse(result.summary.contains("抹茶"))
    }

    @Test fun generateJsonAcceptsThinkTagsFencesUnknownKeysAndNullDefaults() = runBlocking {
        val prompts = mutableListOf<String>()
        val result = workflow { prompt ->
            prompts += prompt
            """
            <think>先分析一下要加什么</think>
            ```json
            {
              "adds": [{"section": "OPEN_TODOS", "topic": "发送", "content": "寄出画稿"}],
              "updates": null,
              "extraComment": "ignored"
            }
            ```
            """.trimIndent()
        }.compressNew(listOf("raw material"), state)

        assertEquals(1, result.calls)
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals("寄出画稿", saved.openTodos.single().content)

        var badCalls = 0
        val proseWrapped = runCatching {
            workflow {
                badCalls++
                "好的，补丁如下：{\"adds\":[]}"
            }.deduplicate(state.renderForPrompt(), Json.encodeToString(state), known)
        }
        assertTrue(proseWrapped.exceptionOrNull() is InvalidSummaryJson)
        assertEquals(2, badCalls)
    }

    @Test fun postPatchCleanupRejectsOverDeletionAndFallsBackSafely() = runBlocking {
        val overlapKnown = CompressionKnownContextData(
            promptSection = "read-only exclusions",
            dedupeTargets = listOf(
                MemoryDedupeTarget(
                    isEmergent = true,
                    title = "偏好",
                    keywords = listOf("抹茶", "无糖"),
                    body = "偏好无糖抹茶拿铁",
                ),
            ),
        )
        val withOverlap = state.copy(
            stableFacts = state.stableFacts + SummaryEntry("F2", "饮品", "喜欢喝无糖抹茶拿铁", 3, 3),
            recentEvents = state.recentEvents.map { it.copy(updatedEpoch = 3) },
        )
        val prompts = mutableListOf<String>()
        val result = workflow { prompt ->
            prompts += prompt
            when (prompts.size) {
                1 -> """{"updates":[]}"""
                2 -> """{"deletes":[{"id":"F1","reason":"bad delete"},{"id":"F2","reason":"covered by memory"}]}"""
                else -> error("Unexpected extra call")
            }
        }.deduplicate(
            withOverlap.renderForPrompt(),
            Json.encodeToString(withOverlap),
            overlapKnown,
        )

        assertEquals(2, result.calls)
        assertEquals(1, result.overlapHitsAfter)
        assertTrue(result.summary.contains("水彩"))
        assertTrue(result.summary.contains("抹茶"))
    }

    @Test fun missingHighActivityDateTriggersSingleTargetedBackfill() = runBlocking {
        val day20 = (1..30).map { i ->
            "<current_time>Sunday, 2026-12-20 12:${i.toString().padStart(2, '0')}:00</current_time>\n[User]: msg $i"
        }
        val day21 = (1..30).map { i ->
            "<current_time>Monday, 2026-12-21 12:${i.toString().padStart(2, '0')}:00</current_time>\n[User]: msg $i"
        }
        val prompts = mutableListOf<String>()
        val result = workflow { prompt ->
            prompts += prompt
            when (prompts.size) {
                1 -> """{"adds":[{"section":"RECENT_EVENTS","topic":"21日进展","content":"完成测试","eventDate":"2026-12-21"}]}"""
                2 -> {
                    assertTrue("<missing_dates>" in prompt && "2026-12-20" in prompt)
                    assertFalse("Monday, 2026-12-21" in prompt.substringAfter("<missing_date_messages>"))
                    """{"adds":[{"section":"RECENT_EVENTS","topic":"20日进展","content":"发布新版本","eventDate":"2026-12-20"}]}"""
                }
                else -> error("Unexpected extra call")
            }
        }.compress(
            day20 + day21, null, null, "2026-12-20 to 2026-12-21", "", known,
            today = LocalDate(2026, 12, 22),
        )
        assertTrue("<active_dates>" in prompts.first())
        assertTrue("2026-12-20: 30 messages" in prompts.first())
        assertEquals(2, result.calls)
        assertTrue(result.refined)
        val dates = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!).recentEvents.map { it.eventDate }.toSet()
        assertEquals(setOf("2026-12-20", "2026-12-21"), dates)
    }

    @Test fun expiredActivityIsNotBackfilledAndSmallCleanPatchSkipsShortening() = runBlocking {
        val date = LocalDate(2027, 1, 10)
        val original = CompressedSummaryState(
            stableFacts = listOf(SummaryEntry("F1", "长期资料", "长".repeat(180), 0, 0)),
            recentEvents = listOf(SummaryEntry("E1", "过期记录", "看了电影", 0, 0, "2027-01-03")),
        )
        val messages = List(30) { "<current_time>2027-01-03 12:00:00</current_time> 旧聊天" }
        val result = workflow {
            assertFalse("<missing_dates>" in it)
            """{"updates":[]}"""
        }.compress(messages, original.renderForPrompt(), Json.encodeToString(original), "today", "", known, today = date)
        assertEquals(1, result.calls)
        assertEquals(1, result.removedCount)
        assertTrue(Json.decodeFromString<CompressedSummaryState>(result.stateJson!!).recentEvents.isEmpty())
        assertEquals(listOf("2027-01-04"), missingHighActivityDates(
            mapOf("2027-01-03" to 30, "2027-01-04" to 30), CompressedSummaryState(), date,
        ))
    }

    @Test fun firstCompressionAlsoExpiresDatedAdditions() = runBlocking {
        val result = workflow {
            """{"adds":[
                {"section":"RECENT_EVENTS","topic":"过期琐事","content":"看了电影","eventDate":"2027-01-03"},
                {"section":"RECENT_EVENTS","topic":"新进度","content":"开始剪辑","eventDate":"2027-01-04"}]}"""
        }.compress(listOf("过去和近况"), null, null, "unknown", "", known, today = LocalDate(2027, 1, 10))
        assertEquals(1, result.calls)
        assertEquals(listOf("新进度"), Json.decodeFromString<CompressedSummaryState>(result.stateJson!!).recentEvents.map { it.topic })
    }

    @Test fun conciseEntriesAboveLegacyTotalBudgetDoNotTriggerShortening() = runBlocking {
        val manyConcise = CompressedSummaryState(
            compressionEpoch = 1,
            recentEvents = (1..60).map { i ->
                val content = CharArray(80) { j -> (0x4E00 + ((i * 83 + j) % 20000)).toChar() }.concatToString()
                SummaryEntry("E$i", "T$i", content, 1, 1, "2026-12-21")
            },
        )
        assertTrue(manyConcise.recentEvents.all { it.content.length <= OVERLONG_ENTRY_CHARS })
        assertTrue(estimateCompressionTokens(manyConcise.renderForPrompt()) > STRUCTURED_SUMMARY_SOFT_MAX_TOKENS)
        val prompts = mutableListOf<String>()
        val result = workflow { prompt ->
            prompts += prompt
            """{"updates":[]}"""
        }.compress(
            listOf("新消息"), manyConcise.renderForPrompt(), Json.encodeToString(manyConcise),
            "2026-12-21", "", known, today = LocalDate(2026, 12, 22),
        )
        assertEquals(0, result.overlapHitsAfter)
        assertEquals(1, result.calls)
        assertEquals("not_needed", result.shortenOutcome)
        assertTrue(prompts.none { "Overlong entries to tighten:" in it })
    }

    @Test fun highConfidenceMemoryDuplicateIsPrunedLocallyWithoutExtraCleanupCall() = runBlocking {
        val exactKnown = CompressionKnownContextData(
            promptSection = "read-only exclusions",
            dedupeTargets = listOf(
                MemoryDedupeTarget(
                    isEmergent = false,
                    title = "退出圈子决定",
                    keywords = emptyList(),
                    body = "用户已决定彻底退出人机恋圈子，专注求职与出国读书规划。",
                ),
            ),
        )
        val result = workflow {
            """{"adds":[{"section":"STABLE_FACTS","topic":"圈子","content":"用户已决定彻底退出人机恋圈子，专注求职与出国读书规划。"}]}"""
        }.compress(
            listOf("raw"),
            state.renderForPrompt(),
            Json.encodeToString(state),
            "today",
            "",
            exactKnown,
        )
        assertEquals(1, result.calls)
        assertEquals(1, result.removedCount)
        assertEquals(0, result.overlapHitsAfter)
        assertFalse(result.summary.contains("退出人机恋圈子"))
    }

    @Test fun normalCompressionSkipsSecondaryOverlapCleanupAndShortening() = runBlocking {
        val overlapKnown = CompressionKnownContextData(
            promptSection = "read-only exclusions",
            dedupeTargets = listOf(
                MemoryDedupeTarget(
                    isEmergent = true,
                    title = "偏好",
                    keywords = listOf("抹茶", "无糖"),
                    body = "偏好无糖抹茶拿铁",
                ),
            ),
        )
        val result = workflow {
            """{"adds":[{"section":"STABLE_FACTS","topic":"饮品","content":"喜欢喝无糖抹茶拿铁"}]}"""
        }.compress(
            listOf("raw"),
            oversized.renderForPrompt(),
            Json.encodeToString(oversized),
            "today",
            "",
            overlapKnown,
            today = LocalDate(2027, 1, 2),
        )
        assertEquals(1, result.calls)
        assertEquals("not_needed", result.shortenOutcome)
        assertTrue(result.overlapHitsAfter > 0)
        assertTrue(result.summary.contains("抹茶"))
    }
}
