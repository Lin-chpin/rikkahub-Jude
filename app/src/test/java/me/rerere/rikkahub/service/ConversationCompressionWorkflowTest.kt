package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class ConversationCompressionWorkflowTest {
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
        assertTrue(extracts.size in 4..6)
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
        assertTrue(estimateCompressionTokens(extracted) <= 30_000)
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
    fun `projection folds tools groups days and leaves normal chat messages intact`() {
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
        assertTrue(projected.contains("[3天前 2026-12-06]"))
        assertTrue(projected.contains("[昨天 2026-12-08]"))
        assertTrue(projected.contains("[今天 2026-12-09]"))
        assertTrue(projected.lineSequence().single { it.contains("[Tool:") }.length <= 220)
        assertFalse(projected.contains("x".repeat(200)))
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
