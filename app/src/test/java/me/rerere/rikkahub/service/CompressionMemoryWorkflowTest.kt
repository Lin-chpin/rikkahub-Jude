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
            """{"items":[{"kind":"long","content":"[表情:得意]"},{"kind":"long","content":"双方约定眨眼代表报平安"}]}"""
        }
        val result = pipeline.extract("约定暗号", assistant.copy(enableMemory = true), CompressionSpeakers("甲", "乙"))
        assertEquals(listOf("双方约定眨眼代表报平安"), result.map { it.content })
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
        val pipeline = CompressionMemoryWorkflow {
            """{"items":[{"kind":"long","content":"不吃辣"},
                {"kind":"event","title":"聚会","content":"吃饭","keywords":["杭州","今天"]},
                {"kind":"event","title":"聚会","content":"吃饭","keywords":["杭州","西.*"]},
                {"kind":"event","title":"西湖之约","content":"约定在西湖碰面","keywords":["西湖","杭州"]}]}"""
        }
        assertEquals(listOf(fact), pipeline.extract("见面吧", assistant, CompressionSpeakers("甲","乙")))
    }

    @Test
    fun onlyOffersNearestFiveAndRejectsForeignUpdate() = runBlocking {
        val old = (1..6).map { ComparedMemory("id$it", fact.copy(content = "西湖$it")) } +
            ComparedMemory("foreign", CompressionMemory("long", "西湖"))
        var seen = ""
        val pipeline = CompressionMemoryWorkflow {
            seen = it
            """{"action":"update","id":"foreign","merged":{"kind":"event","title":"湖","content":"杭州","keywords":["西湖","杭州"]}}"""
        }
        pipeline.merge(fact, old) { _, _ -> fail() }
        assertFalse(seen.contains("foreign"))
        assertEquals(5, Regex("id[1-6]").findAll(seen).count())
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
}
