package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
        CompressionSpeakers("Alice", "Bob"), generate,
    )

    private suspend fun StructuredSummaryWorkflow.compressNew(
        messages: List<String>, previous: CompressedSummaryState? = null,
    ) = compress(messages, previous?.renderForPrompt(), previous?.let { Json.encodeToString(it) },
        "today", 2000, "", known)

    @Test fun incrementalExtractionKeepsTheOldStateOutOfPhaseA() = runBlocking {
        val prompts = mutableListOf<String>()
        val result = workflow {
            prompts += it
            if (prompts.size == 1) "increment only" else add
        }.compressNew(listOf("raw material"), state)
        assertEquals(2, result.calls)
        assertTrue(prompts.first().contains("raw material"))
        assertFalse(prompts.first().contains("试了水彩"))
        assertTrue(prompts.all { it.contains("read-only exclusions") && it.contains("Alice") })
        assertTrue(prompts.last().contains("increment only"))
        assertTrue(prompts.last().contains("[stale_candidate]"))
        assertFalse(prompts.last().contains("raw material"))
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(4, saved.compressionEpoch)
        assertEquals(state.stableFacts, saved.stableFacts)
        assertEquals(state.recentEvents, saved.recentEvents)
        assertEquals("T1", saved.openTodos.single().id)
        assertEquals(saved.renderForPrompt(), result.summary)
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
        assertEquals(1, saved.compressionEpoch)
        assertEquals(SummaryEntry("T1", "发送", "寄画", 0, 1), saved.openTodos.single())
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
        val prompts = mutableListOf<String>()
        val result = workflow { prompt ->
            prompts += prompt
            when (prompts.size) {
                1 -> "new note"
                2 -> """{"adds":[{"section":"STABLE_FACTS","topic":"饮品","content":"喜欢喝无糖抹茶拿铁"}]}"""
                3 -> """{"deletes":[{"id":"F2","reason":"covered by memory"}]}"""
                else -> error("Unexpected extra call")
            }
        }.compress(
            listOf("raw"),
            state.renderForPrompt(),
            Json.encodeToString(state),
            "today",
            2000,
            "",
            overlapKnown,
        )
        assertEquals(3, result.calls)
        assertTrue(prompts[1].contains("Keep each topic in one section"))
        assertTrue(prompts[2].contains("<audit_hits>"))
        assertTrue(result.refined)
        assertEquals(0, result.overlapHitsAfter)
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(4, saved.compressionEpoch)
        assertFalse(result.summary.contains("抹茶"))
    }

    @Test fun generateJsonAcceptsThinkTagsFencesUnknownKeysAndNullDefaults() = runBlocking {
        val prompts = mutableListOf<String>()
        val result = workflow { prompt ->
            prompts += prompt
            if (prompts.size == 1) {
                "incremental note"
            } else {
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
            }
        }.compressNew(listOf("raw material"), state)

        assertEquals(2, result.calls)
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
        val prompts = mutableListOf<String>()
        val result = workflow { prompt ->
            prompts += prompt
            when (prompts.size) {
                1 -> "new note"
                2 -> """{"adds":[{"section":"STABLE_FACTS","topic":"饮品","content":"喜欢喝无糖抹茶拿铁"}]}"""
                3 -> """{"deletes":[{"id":"F1","reason":"bad delete"},{"id":"F2","reason":"covered by memory"}]}"""
                else -> error("Unexpected extra call")
            }
        }.compress(
            listOf("raw"),
            state.renderForPrompt(),
            Json.encodeToString(state),
            "today",
            2000,
            "",
            overlapKnown,
        )

        assertEquals(3, result.calls)
        assertFalse(result.refined)
        assertEquals(1, result.overlapHitsAfter)
        assertTrue(result.summary.contains("水彩"))
        assertTrue(result.summary.contains("抹茶"))
    }
}
