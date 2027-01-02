package me.rerere.rikkahub.data.ai.tools

import java.nio.file.Files
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.transformers.transformMessages
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.model.PromptInjection.RegexInjection
import org.junit.Assert.*
import org.junit.Test

class EmergentRecallTest {
    @Test fun casualGateAndHistoryWindow() {
        listOf("嗯", "哈哈！", "晚安", "好呀").forEach { assertNull(recallQuery(listOf(UIMessage.user(it)))) }
        val query = recallQuery((1..5).map { UIMessage.user("对话$it") } + UIMessage.user("晚安那天发生了什么？"))!!
        assertFalse("对话2" in query)
        assertTrue("对话5" in query)
    }

    @Test fun switchesAt101AndRejectsUnknownIds() = runBlocking {
        val entries = (1..101).map { RegexInjection(name = "event-$it!", content = "private-body") }
        chooseMemories("query", entries.take(100), { error("unexpected shortlist") }) {
            assertTrue("event-100!" in it && "private-body" !in it)
            """{"ids":[]}"""
        }
        val result = chooseMemories("query", entries, { entries.take(20) }) { prompt ->
            assertFalse("event-21!" in prompt)
            """{"ids":[${listOf(80, 1, 1, 2, 3, 4).joinToString { "\"${entries[it].id}\"" }}]}"""
        }
        assertEquals(entries.slice(1..3).map { it.id }.toSet(), result)
        assertEquals(entries.last(), lexicalMemories("event-101!", entries).first())
    }

    @Test fun embeddingFailureAndTimeoutStillOfferLocalMatchesForSelection() = runBlocking {
        val entries = (1..101).map { RegexInjection(name = "event-$it!") }
        val reasons = mutableListOf<String>()
        for (timeout in listOf(false, true)) {
            val selected = boundedRecall {
                chooseMemories("event-101!", entries, {
                    shortlistMemories("event-101!", entries, if (timeout) 20 else 1000, { reasons += it }) {
                        if (timeout) delay(500)
                        error("network")
                    }
                }) { prompt ->
                    assertTrue(entries.last().id.toString() in prompt)
                    """{"ids":["${entries.last().id}"]}"""
                }
            }
            assertEquals(setOf(entries.last().id), selected)
        }
        assertEquals(listOf("embedding_failed", "embedding_timeout"), reasons)
    }

    @Test fun constantAndDisabledEntriesDoNotCompeteForRecall() {
        val regular = RegexInjection(name = "event")
        assertTrue(regular.isRecallCandidate("model"))
        assertFalse(regular.copy(constantActive = true).isRecallCandidate("model"))
        assertFalse(regular.copy(enabled = false).isRecallCandidate("model"))
    }

    @Test fun cancellationIsNotAnEmbeddingFailure() = runBlocking {
        val cancellation = object : CancellationException("caller") {}
        try {
            boundedRecall {
                shortlistMemories("query", emptyList(), onFallback = { fail() }) { throw cancellation }
                emptySet()
            }
            fail()
        } catch (cause: CancellationException) {
            assertSame(cancellation, cause)
        }
    }

    @Test fun errorsAndTimeoutReturnNoExtraMemories() = runBlocking {
        assertTrue(boundedRecall { error("network") }.isEmpty())
        assertTrue(boundedRecall(20) { delay(500); setOf(Uuid.random()) }.isEmpty())
    }

    @Test fun independentCacheSurvivesRestartAndExceedsToolLru() = runBlocking {
        val root = Files.createTempDirectory("memory-vectors").toFile()
        try {
            val entries = (1..140).map { RegexInjection(name = "event$it") }
            val results = MemoryVectorIndex(root).rank("query", entries, "route") { texts ->
                texts.map { if (it == "query" || it.startsWith("event140\n")) listOf(1f, 0f) else listOf(0f, 1f) }
            }
            assertEquals(20, results.size)
            assertEquals(entries.last(), results.first())
            MemoryVectorIndex(root).rank("query", entries, "route") {
                assertEquals(listOf("query"), it)
                listOf(listOf(1f, 0f))
            }
            assertFalse(root.resolve("mcp_tool_embeddings_v1").exists())
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun mergesWithKeywordsWithoutTouchingSystemOrEarlyPrefix() {
        val assistant = Assistant(enableEmergentMemory = true)
        val hit = RegexInjection(keywords = listOf("海边"), content = "keyword-memory")
        val semantic = RegexInjection(content = "smart-memory")
        val disabled = RegexInjection(enabled = false, content = "disabled-memory")
        val book = Lorebook(emergentMemoryOwnerKey = emergentMemoryAssistantOwnerKey(assistant.id),
            entries = listOf(hit, semantic, disabled))
        val messages = listOf(UIMessage.system("prefix")) + (1..20).map { UIMessage.user("海边$it") }
        val projected = transformMessages(messages, assistant.copy(lorebookIds = setOf(book.id)), emptyList(),
            listOf(book), recalledEntryIds = book.entries.map { it.id }.toSet(), stickerProtocol = true)
        assertEquals(messages.take(10), projected.take(10))
        val text = projected.joinToString { it.toText() }
        assertEquals(1, Regex("keyword-memory").findAll(text).count())
        assertTrue("smart-memory" in text && "disabled-memory" !in text && "[表情:" in text)
    }
}
