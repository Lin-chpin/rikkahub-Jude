package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import kotlin.uuid.Uuid

class ConversationCompressionWorkflowTest {
    @Test
    fun cleanSummaryRejectsConcurrentReplacementButPreservesAppendedHistory() {
        val nodes = listOf(MessageNode.of(UIMessage.user("old")), MessageNode.of(UIMessage.user("current")))
        val base = Conversation(assistantId = Uuid.random(), messageNodes = nodes,
            compressedSummary = "before", compressedMessageNodeIds = setOf(nodes.first().id))
        val latest = base.copy(messageNodes = nodes + MessageNode.of(UIMessage.user("new")))
        val saved = requireNotNull(latest.withCleanedSummary(base, "clean"))
        assertSame(latest.messageNodes, saved.messageNodes)
        assertEquals(latest.copy(compressedSummary = "clean"), saved)
        assertNull(saved.withCleanedSummary(base, "late"))
        assertNull(latest.copy(compressedMessageNodeIds = emptySet()).withCleanedSummary(base, "late"))
        assertNull(latest.copy(id = Uuid.random()).withCleanedSummary(base, "late"))
        assertNull(latest.withCleanedSummary(base, " "))
    }

    @Test
    fun failedSummarySaveRollsBackOnlyItsOwnEditAcrossStreamingUpdates() {
        val previous = Conversation(assistantId = Uuid.random(), messageNodes = emptyList(), compressedSummary = "old")
        val attempt = previous.copy(compressedSummary = "cleaned")
        val streaming = attempt.copy(messageNodes = listOf(MessageNode.of(UIMessage.assistant("new reply"))))
        assertEquals(streaming.copy(compressedSummary = "old"), streaming.rollbackSummarySave(attempt, previous))
        val edited = streaming.copy(compressedSummary = "newer")
        assertSame(edited, edited.rollbackSummarySave(attempt, previous))
        val shifted = streaming.copy(compressedMessageNodeIds = setOf(streaming.messageNodes.first().id))
        assertSame(shifted, shifted.rollbackSummarySave(attempt, previous))
    }

    private val event = MemoryDedupeTarget(true, "春招安排", listOf("面试", "复盘", " 面试 ", ""), "周三下午去科技园参加面试")

    @Test
    fun pointersAreAuditedPerLineWithoutTargets() {
        val pointers = listOf("已存记忆", "已存入长期记忆", "另存为两条记忆", "浮现记忆库", "emergent_memory", "memergent_memory")
        val hits = detectSummaryMemoryOverlaps(pointers.joinToString("\n") + "\n已存文档，记忆测试", emptyList())
        assertEquals(pointers.size, hits.size)
        pointers.forEach { pointer -> assertTrue(hits.any { pointer in it }) }
    }

    @Test
    fun keywordPairsMustBelongToOneEmergentMemoryAndOneLine() {
        val other = event.copy(title = "旅行", keywords = listOf("机票", "行李"))
        assertTrue(detectSummaryMemoryOverlaps("面试面试，机票\n复盘", listOf(event, other)).isEmpty())
        assertTrue(detectSummaryMemoryOverlaps("复盘面试", listOf(event.copy(isEmergent = false))).isEmpty())
        assertTrue(event.title in detectSummaryMemoryOverlaps("面试过后要复盘", listOf(event)).single())
        assertEquals(1, detectSummaryMemoryOverlaps(event.body + "并复盘", listOf(event)).size)
    }

    @Test
    fun trigramsRequireSixDistinctMatchesAnd28PercentOfTheShorterSide() {
        val memory = MemoryDedupeTarget(false, "偏好", emptyList(), "abcdefghijklmnopqrstuvwxyz0")
        fun hits(line: String) = detectSummaryMemoryOverlaps(line, listOf(memory)).size
        assertEquals(0, hits("abcdefg"))
        assertEquals(1, hits("abc，d ef！gh"))
        // Both candidates have 25 unique trigrams. Six shared is below 28%, seven is exactly 28%.
        assertEquals(0, hits("abcdefgh1234567899876543210"))
        assertEquals(1, hits("abcdefghi123456789987654321"))
        assertEquals(0, hits("abc".repeat(20)))
    }

    @Test
    fun oneGenericKeywordDoesNotCauseASecondRequest() = runBlocking {
        val result = ConversationCompressionWorkflow { "面试地点待定" }
            .compress(listOf("讨论".repeat(100)), null, "", 1000, "", dedupeTargets = listOf(event))
        assertEquals(1, result.calls)
        assertEquals(0, result.overlapHitsBefore)
        assertEquals(0, result.overlapHitsAfter)
    }

    @Test
    fun overlapRefinementNamesTheTargetAndAcceptsLongerCleanText() = runBlocking {
        val requests = mutableListOf<CompressionRequest>()
        val first = "面试复盘，周四看牙\n已存记忆"
        val clean = "长期事实与重要约定：无新增\n近期进展与当前状态：周四看牙，具体时间尚未确定。"
        val result = ConversationCompressionWorkflow {
            requests += it
            if (requests.size == 1) first else clean
        }.compress(listOf("历史".repeat(100)), "旧摘要", "", 1000, "", "reference", listOf(event))
        assertEquals(2, requests.size)
        val refine = requests.last()
        assertEquals(first, refine.content)
        listOf("0.", event.title, "已存记忆", "reference").forEach { assertTrue(it in refine.requiredInstructions) }
        assertEquals(clean, result.summary)
        assertEquals(2, result.overlapHitsBefore)
        assertEquals(0, result.overlapHitsAfter)
    }

    @Test
    fun overlapRefinementRejectsBlankOrShorterEquallyRepetitiveText() = runBlocking {
        for (answer in listOf("面试复盘", "  ", "<think>thought</think>")) {
            val first = "面试后复盘，周四看牙"
            var calls = 0
            val result = ConversationCompressionWorkflow {
                if (++calls == 1) first else answer
            }.compress(listOf("历史"), null, "", 1000, "", dedupeTargets = listOf(event))
            assertEquals(2, calls)
            assertEquals(first, result.summary)
            assertEquals(1, result.overlapHitsAfter)
        }
    }

    @Test
    fun existingSummaryCleanupUsesFreshReferenceAndAuditsTheDraft() = runBlocking {
        val original = "长期事实：面试后复盘\n近期：周四看牙"
        for (needsRefine in listOf(false, true)) {
            val requests = mutableListOf<CompressionRequest>()
            val result = ConversationCompressionWorkflow {
                requests += it
                if (needsRefine && requests.size == 1) "面试复盘，周四看牙" else "长期事实：无新增\n近期：周四看牙"
            }.cleanExistingSummary(original, "current reference", listOf(event))
            assertEquals(original, requests.first().content)
            assertTrue(requests.all { "current reference" in it.requiredInstructions })
            assertEquals(if (needsRefine) 2 else 1, requests.size)
            assertEquals(if (needsRefine) 1 else 0, result.overlapHitsBefore)
            assertEquals(0, result.overlapHitsAfter)
            assertEquals("长期事实：无新增\n近期：周四看牙", result.summary)
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun compressionSkipsCurrentAndLegacyMemoryToolCallsAndReceiptsOnly() {
        val names = listOf("emergent_memory", "memory_tool", "create_memory", "edit_memory", "delete_memory")
        val parts = names.flatMap { name ->
            listOf(
                UIMessagePart.Tool("id", name, "{}", output = listOf(UIMessagePart.Text("hidden receipt"))),
                UIMessagePart.ToolCall("legacy", name, "{}"),
                UIMessagePart.ToolResult("legacy", name, JsonPrimitive("hidden receipt"), JsonNull),
            )
        } + UIMessagePart.Tool("other", "search_web", "{}", output = listOf(UIMessagePart.Text("visible result"))) +
            UIMessagePart.Text("周四看牙")
        val unexecutedTool = UIMessagePart.Tool("pending-id", "fetch_url", "{}")
        val projected = renderConversationCompressionInput(
            listOf(UIMessage.assistant("").copy(parts = parts + unexecutedTool)),
        )
        names.forEach { assertFalse(it in projected) }
        assertFalse("hidden receipt" in projected)
        assertFalse("visible result" in projected)
        assertTrue("[Tool: search_web -> 已调用，结果已折叠]" in projected)
        assertTrue("[Tool: fetch_url -> 未完成]" in projected)
        assertTrue("周四看牙" in projected)
    }

    @Test
    fun `custom template cannot omit read only exclusions and chat requests have no fixed target`() = runBlocking {
        val prompts = mutableListOf<String>()
        val settings = me.rerere.rikkahub.data.datastore.Settings.dummy().copy(compressPrompt = "{content}")
        ConversationCompressionWorkflow { request ->
            assertNull(request.targetTokens)
            prompts += renderCompressionPrompt(settings, request.content, request.targetTokens,
                request.additionalContext, requiredInstructions = request.requiredInstructions)
            "summary"
        }.compress(listOf("history"), "prior summary", "earlier", 1000, "",
            knownContext = "<already_known_do_not_repeat>resident persona</already_known_do_not_repeat>")
        assertEquals(1, prompts.size)
        assertTrue(prompts.single().contains("resident persona"))
        assertTrue(prompts.single().contains("prior summary"))
        assertFalse(prompts.single().contains("1000 tokens"))
    }

    @Test
    fun `40k history and previous summary use one request`() = runBlocking {
        val inputs = mutableListOf<CompressionRequest>()
        val result = ConversationCompressionWorkflow { request ->
            inputs += request
            "中".repeat(1000)
        }.compress(listOf("中".repeat(40_000)), "old facts", "2026-12-01 to 2026-12-06", 1000, "user rules")
        assertEquals("direct", result.path)
        assertEquals(1, result.calls)
        assertTrue(inputs.single().content.contains("old facts"))
        assertTrue(inputs.single().additionalContext.contains("existing rolling summary as a protected baseline"))
        assertTrue(inputs.single().additionalContext.contains("user rules"))
        assertTrue(inputs.single().content.contains("2026-12-01 to 2026-12-06"))
        assertTrue(inputs.single().content.contains("approx. 3 tokens"))
        assertFalse(result.refined)
    }

    @Test
    fun `large window model compresses 250k directly without extraction`() = runBlocking {
        val requests = mutableListOf<CompressionRequest>()
        val result = ConversationCompressionWorkflow { request ->
            requests += request
            "final summary"
        }.compress(List(25) { "中".repeat(10_000) }, "old", "earlier", 1000, "")
        assertEquals("direct", result.path)
        assertEquals(1, result.calls)
        assertTrue(estimateCompressionTokens(requests.single().content) > 250_000)
        assertTrue(requests.single().requiredInstructions.isEmpty())
    }

    @Test
    fun `refines once above either the soft limit or the redundancy ratio`() = runBlocking {
        for ((size, historySize, shouldRefine) in listOf(
            Triple(4000, 40_000, false), Triple(4001, 40_000, true),
            // "New messages:" and its newline contribute four tokens to the direct request.
            Triple(3500, 9996, false), Triple(3501, 9996, true),
            Triple(7000, 10_000, true),
        )) {
            var calls = 0
            val result = ConversationCompressionWorkflow {
                calls++
                "中".repeat(if (calls == 1) size else 950)
            }.compress(listOf("中".repeat(historySize)), null, "unknown", 1000, "")
            assertEquals(if (shouldRefine) 2 else 1, calls)
            assertEquals(if (shouldRefine) 950 else size, estimateCompressionTokens(result.summary))
        }
    }

    @Test
    fun `safety refinement adopts only shorter nonblank answers`() = runBlocking {
        for (answer in listOf("中".repeat(950), "中".repeat(8000), "", "<think>hidden</think>")) {
            var calls = 0
            var refinement = ""
            val first = "中".repeat(7500)
            val result = ConversationCompressionWorkflow { request ->
                calls++
                if (calls == 1) first else { refinement = request.requiredInstructions; answer }
            }.compress(listOf("history"), null, "unknown", 1000, "retain style")
            assertEquals(2, calls)
            assertTrue(refinement.contains("7500 tokens"))
            assertTrue(refinement.contains("4000 tokens"))
            assertTrue(refinement.contains("1. First remove resolved trivia"))
            assertTrue(refinement.contains("2. Then condense lengthy accounts in the stable section"))
            assertTrue(refinement.contains("3. Never delete core facts, important agreements or relationship milestones"))
            assertFalse(refinement.contains("1000 tokens"))
            assertEquals(if (answer.length == 950) answer else first, result.summary)
        }
    }

    @Test
    fun `250k history extracts chronological facts then summarizes globally once`() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<CompressionRequest>())
        val result = ConversationCompressionWorkflow { request ->
            requests += request
            if (request.requiredInstructions.isEmpty()) throw HttpException("context_length_exceeded", statusCode = 400)
            if (request.requiredInstructions.startsWith("Extract")) {
                delay(1)
                "dated note: " + request.content.take(30)
            } else "global summary"
        }.compress(List(25) { "[2026-12-${it + 1}]\n" + "中".repeat(10_000) }, "old facts", "earlier", 1000, "")
        val extracts = requests.filter { it.requiredInstructions.startsWith("Extract") }
        val finals = requests.filter { it.requiredInstructions.startsWith("Produce the single final") }
        assertEquals("two_stage", result.path)
        assertTrue(extracts.size in 2..4)
        assertEquals(1, finals.size)
        assertTrue(extracts.all { it.targetTokens == null && !it.content.contains("old facts") })
        assertTrue(finals.single().content.contains("old facts"))
        assertTrue(finals.single().additionalContext.contains("existing rolling summary as a protected baseline"))
        assertTrue(extracts.none { it.additionalContext.contains("existing rolling summary") })
        assertEquals(extracts.size, Regex("dated note:").findAll(finals.single().content).count())
        assertEquals("global summary", result.summary)
        assertEquals(extracts.size + 2, result.calls)
    }

    @Test
    fun `context limit retries only oversized blocks down to small window budget`() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<CompressionRequest>())
        val result = ConversationCompressionWorkflow { request ->
            requests += request
            if (estimateCompressionTokens(request.content) > 20_000) {
                throw HttpException("maximum context length exceeded", statusCode = 400)
            }
            if (request.requiredInstructions.startsWith("Extract")) "[2026-12-09] fact" else "final"
        }.compress(List(6) { "[2026-12-09]\n" + "中".repeat(10_000) }, null, "unknown", 1000, "")
        assertEquals("two_stage", result.path)
        assertEquals("final", result.summary)
        assertTrue(requests.any { it.requiredInstructions.startsWith("Extract") })
        assertTrue(requests.count { it.requiredInstructions.startsWith("Produce the single final") } == 1)
    }

    @Test
    fun `oversized message keeps head tail and omission marker only in fallback`() = runBlocking {
        val message = "HEAD" + "中".repeat(250_000) + "TAIL"
        var extracted = ""
        val result = ConversationCompressionWorkflow { request ->
            if (request.requiredInstructions.isEmpty()) throw HttpException("context_length_exceeded", statusCode = 400)
            if (request.requiredInstructions.startsWith("Extract")) { extracted = request.content; "fact" } else "final"
        }.compress(listOf(message), null, "unknown", 1000, "")
        assertEquals("two_stage", result.path)
        assertTrue(extracted.contains("HEAD"))
        assertTrue(extracted.contains("TAIL"))
        assertTrue(extracted.contains("Middle of oversized message omitted"))
        assertTrue(estimateCompressionTokens(extracted) <= COMPRESSION_FACT_INPUT_TOKENS / 2)
        assertEquals(250_008, message.length)
    }

    @Test
    fun `unrelated provider errors never trigger expensive fallback`() = runBlocking {
        var calls = 0
        try {
            ConversationCompressionWorkflow {
                calls++
                throw HttpException("bad api key", statusCode = 401)
            }.compress(listOf("history"), null, "unknown", 1000, "")
            fail("Expected error")
        } catch (_: HttpException) { assertEquals(1, calls) }
    }

    @Test
    fun `token rate limits are not context window limits`() {
        assertFalse(HttpException("token limit exceeded per minute", statusCode = 429).isCompressionContextLimit())
        assertTrue(HttpException("context_length_exceeded", statusCode = 400).isCompressionContextLimit())
        assertFalse(CancellationException("context window").isCompressionContextLimit())
    }

    @Test
    fun `fact notes are sent to a single global final request without rolling copies`() = runBlocking {
        var finalCalls = 0
        val result = ConversationCompressionWorkflow { request ->
            when {
                request.requiredInstructions.isEmpty() -> throw HttpException("context_length_exceeded", statusCode = 400)
                request.requiredInstructions.startsWith("Extract") -> {
                    if (request.content.contains("SOURCE")) "NOTE" + "中".repeat(20_000) else "reduced dated facts"
                }
                else -> { finalCalls++; "final global summary" }
            }
        }.compress(List(25) { "SOURCE" + "中".repeat(10_000) }, "prior", "earlier", 1000, "")
        assertEquals("two_stage", result.path)
        assertEquals(1, finalCalls)
        assertEquals("final global summary", result.summary)
    }

    @Test(expected = CancellationException::class)
    fun `cancellation propagates from optional refinement`() = runBlocking {
        var calls = 0
        ConversationCompressionWorkflow {
            calls++
            if (calls == 1) "中".repeat(7500) else throw CancellationException("cancel")
        }.compress(listOf("history"), null, "unknown", 1000, "")
        Unit
    }

    @Test
    fun `projection folds tools uses user time anchors and leaves normal chat messages intact`() {
        val tool = UIMessagePart.Tool("id", "search_web", "{}",
            output = listOf(UIMessagePart.Text("{\"payload\":\"" + "x".repeat(9000) + "\"}")))
        val messages = listOf(
            UIMessage.user("first").copy(createdAt = LocalDateTime.parse("2026-12-06T09:00:00")),
            UIMessage.assistant("").copy(parts = listOf(tool), createdAt = LocalDateTime.parse("2026-12-08T09:00:00")),
            UIMessage.user("today").copy(createdAt = LocalDateTime.parse("2026-12-09T09:00:00")),
            UIMessage.user("  "), UIMessage.system("redundant receipt"), UIMessage.system("redundant receipt"),
        )
        val original = messages.toList()
        val projected = renderConversationCompressionInput(messages, LocalDate.parse("2026-12-09"))
        assertTrue(projected.contains("2026-12-06 09:00:00"))
        assertFalse(projected.contains("2026-12-08"))
        assertTrue(projected.contains("2026-12-09 09:00:00"))
        assertFalse(projected.contains("[3天前"))
        assertFalse(projected.contains("[昨天"))
        assertFalse(projected.contains("[今天"))
        assertTrue(projected.contains("[Tool: search_web -> 已调用，结果已折叠]"))
        assertFalse(projected.contains("payload"))
        assertFalse(projected.contains("x".repeat(20)))
        assertEquals(1, Regex("redundant receipt").findAll(projected).count())
        assertEquals(original, messages)
        assertEquals("first", messages.first().toText())
        assertEquals(tool, messages[1].parts.single())
    }

    @Test(expected = IllegalStateException::class)
    fun `empty first answer cannot be persisted`() = runBlocking {
        ConversationCompressionWorkflow { "<think>only thinking</think>" }
            .compress(listOf("history"), null, "unknown", 1000, "")
        Unit
    }
}
