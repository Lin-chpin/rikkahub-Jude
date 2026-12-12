package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.EmergentMemoryTarget
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.emergentMemoryTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class EmergentMemoryToolsTest {
    private val assistant = Assistant(name = "A")
    private val target = Conversation(assistantId = assistant.id, messageNodes = emptyList()).emergentMemoryTarget(assistant)

    @Test
    fun proactiveInstructionsStayStaticAcrossModelsHistoryAndMemoryTargets() {
        val store = TestStore()
        val tool = store.tool()
        val first = tool.systemPrompt(Model(modelId = "first-model"), emptyList())
        val next = tool.systemPrompt(Model(modelId = "second-model"), listOf(UIMessage.user("A newly discussed event")))
        val otherTarget = TestStore(target.copy(defaultLorebookName = "Another memory book", conversationId = Uuid.random())).tool()
        assertTrue(first.isNotBlank())
        assertEquals(first, next)
        assertEquals(first, otherTarget.systemPrompt(Model(modelId = "third-model"), listOf(UIMessage.assistant("Another reply"))))
        assertTrue(first.contains("Proactively and quietly"))
        assertTrue(first.contains("keyword-triggered"))
        assertFalse(first.contains("memory_tool"))
        assertTrue(tool.description.startsWith("Proactively save and update"))
        assertTrue(tool.description.contains("call `action=\"create\"` directly"))
        assertFalse(tool.description.contains("memory_tool"))
        assertFalse(tool.description.contains("Before adding, use action=\"list\""))
        val permanentMemoryTool = buildMemoryTools(Json, { error("unused") }, { _, _ -> error("unused") }, {}).single()
        assertTrue(permanentMemoryTool.description.contains("every single turn"))
        assertFalse(permanentMemoryTool.description.contains("emergent_memory"))
        assertFalse(permanentMemoryTool.description.contains("work-related notes"))
        assertFalse(permanentMemoryTool.description.contains("plans"))
        assertEquals(0, store.reads)
        assertEquals(0, store.updates)
    }

    @Test
    fun listDoesNotCreateAndSchemaOnlyExposesFiveFields() = runBlocking {
        val store = TestStore()
        val tool = store.tool()
        val result = tool.execute(Json.parseToJsonElement("""{"action":"list"}"""))
        assertEquals("""{"exists":false,"entries":[]}""", (result.single() as UIMessagePart.Text).text)
        assertEquals(0, store.updates)
        assertTrue(store.settings.lorebooks.isEmpty())
        assertEquals(setOf("action", "entry_id", "name", "keywords", "content"), (tool.parameters() as InputSchema.Obj).properties.keys)
    }

    @Test
    fun createNormalizesFieldsAndWritesSafeDefaultsAndAssistantBinding() = runBlocking {
        val store = TestStore()
        store.create()
        val book = store.settings.lorebooks.single()
        val entry = book.entries.single()
        assertEquals(0, store.reads)
        assertEquals(target.ownerKey, book.emergentMemoryOwnerKey)
        assertTrue(book.id in store.settings.assistants.single().lorebookIds)
        assertEquals("Meeting", entry.name)
        assertEquals(listOf("beach", "Friday"), entry.keywords)
        assertEquals("A and B agreed to meet.", entry.content)
        assertEquals(InjectionPosition.AT_DEPTH, entry.position)
        assertEquals(2, entry.injectDepth)
        assertEquals(4, entry.scanDepth)
        assertEquals(MessageRole.USER, entry.role)
        assertTrue(entry.enabled)
        assertFalse(entry.useRegex)
        assertFalse(entry.constantActive)
        assertFalse(entry.caseSensitive)
        assertFalse(entry.preserveRole)
    }

    @Test
    fun renamedMovedAndUncheckedBookIsReusedWhileAdvancedEntryFieldsSurviveEdit() = runBlocking {
        val store = TestStore()
        store.create()
        val original = store.settings.lorebooks.single()
        val folderId = Uuid.random()
        val advanced = original.entries.single().copy(enabled = false, useRegex = true, scanDepth = 9, injectDepth = 7, priority = 23)
        store.settings = store.settings.copy(
            lorebooks = listOf(original.copy(name = "User name", folderId = folderId, enabled = false, entries = listOf(advanced))),
            assistants = listOf(assistant.copy(lorebookIds = emptySet())),
        )
        store.create()
        store.execute("""{"action":"edit","entry_id":"${advanced.id}","content":"Updated","name":" ","keywords":[]}""")
        val updated = store.settings.lorebooks.single()
        assertEquals(original.id, updated.id)
        assertEquals("User name", updated.name)
        assertEquals(folderId, updated.folderId)
        assertFalse(updated.enabled)
        assertEquals(advanced.copy(content = "Updated"), updated.entries.first())
        assertTrue(store.settings.assistants.single().lorebookIds.isEmpty())
    }

    @Test
    fun deletionKeepsShellAndManualBookDeletionAllowsRecreation() = runBlocking {
        val store = TestStore()
        store.create()
        val original = store.settings.lorebooks.single()
        store.execute("""{"action":"delete","entry_id":"${original.entries.single().id}"}""")
        assertEquals(original.id, store.settings.lorebooks.single().id)
        assertTrue(store.settings.lorebooks.single().entries.isEmpty())
        store.settings = store.settings.copy(lorebooks = emptyList())
        store.create()
        assertNotEquals(original.id, store.settings.lorebooks.single().id)
    }

    @Test
    fun conversationScopedCreationBindsOnlyConversationAndOnlyOnInitialCreate() = runBlocking {
        val scoped = target.copy(isConversationScoped = true, bindToConversationLorebooks = true)
        val store = TestStore(scoped)
        store.create()
        store.create()
        assertEquals(listOf(store.settings.lorebooks.single().id), store.bound)
        assertTrue(store.settings.assistants.single().lorebookIds.isEmpty())
    }

    @Test
    fun assistantScopedCreationAlsoBindsConversationWhenCustomInjectionIsEnabled() = runBlocking {
        val store = TestStore(target.copy(bindToConversationLorebooks = true))
        store.create()
        assertEquals(listOf(store.settings.lorebooks.single().id), store.bound)
        assertTrue(store.settings.lorebooks.single().id in store.settings.assistants.single().lorebookIds)
    }

    @Test
    fun concurrentCreatesUseLatestAtomicSnapshotAndNeverDuplicateBook() = runBlocking {
        val store = TestStore()
        coroutineScope { (1..8).map { async { store.create() } }.awaitAll() }
        assertEquals(1, store.settings.lorebooks.size)
        assertEquals(8, store.settings.lorebooks.single().entries.size)
        assertEquals(8, store.settings.lorebooks.single().entries.map { it.id }.distinct().size)
    }

    @Test
    fun invalidWritesAndMissingEntryNeverCreateOrMutateBook() = runBlocking {
        val store = TestStore()
        listOf(
            """{"action":"create","name":" ","keywords":["x"],"content":"y"}""",
            """{"action":"create","name":"x","keywords":[" "],"content":"y"}""",
            """{"action":"edit","entry_id":"${Uuid.random()}","content":"y"}""",
            """{"action":"delete"}""",
        ).forEach { input -> assertTrue(runCatching { store.execute(input) }.isFailure) }
        assertTrue(store.settings.lorebooks.isEmpty())
    }

    @Test(timeout = 5000)
    fun cancellationAfterSettingsCommitStillCompletesInitialConversationBinding() = runBlocking {
        val settingsCommitted = CompletableDeferred<Unit>()
        val allowUpdateReturn = CompletableDeferred<Unit>()
        val bindingStarted = CompletableDeferred<Unit>()
        val allowBindingFinish = CompletableDeferred<Unit>()
        val requestParent = Job()
        var settings = Settings(assistants = listOf(assistant))
        val bound = mutableListOf<Uuid>()
        val tool = buildEmergentMemoryTool(
            target = target.copy(isConversationScoped = true, bindToConversationLorebooks = true),
            readSettings = { settings },
            updateSettings = { transform ->
                settings = transform(settings)
                settingsCommitted.complete(Unit)
                allowUpdateReturn.await()
            },
            onBindConversationLorebook = { bookId ->
                bindingStarted.complete(Unit)
                allowBindingFinish.await()
                bound += bookId
            },
        )
        val operation = launch(requestParent) {
            tool.execute(Json.parseToJsonElement("""{"action":"create","name":"Meeting","keywords":["beach"],"content":"A and B agreed to meet."}"""))
        }
        try {
            settingsCommitted.await()
            requestParent.cancel()
            allowUpdateReturn.complete(Unit)
            bindingStarted.await()
            assertFalse(operation.isCompleted)
            allowBindingFinish.complete(Unit)
            operation.join()
            assertEquals(listOf(settings.lorebooks.single().id), bound)
            assertTrue(operation.isCancelled)
        } finally {
            allowUpdateReturn.complete(Unit)
            allowBindingFinish.complete(Unit)
            requestParent.cancel()
            operation.join()
        }
    }

    @Test
    fun cancellationBeforeWriteBeginsDoesNotCreateOrBindBook() = runBlocking {
        val store = TestStore(target.copy(bindToConversationLorebooks = true))
        val operation = launch {
            currentCoroutineContext().cancel()
            store.create()
        }
        operation.join()
        assertTrue(operation.isCancelled)
        assertEquals(0, store.updates)
        assertTrue(store.settings.lorebooks.isEmpty())
        assertTrue(store.bound.isEmpty())
    }

    @Test
    fun persistenceAndBindingFailuresStillPropagate() = runBlocking {
        val failure = IllegalStateException("Persistence unavailable")
        val create = Json.parseToJsonElement("""{"action":"create","name":"Meeting","keywords":["beach"],"content":"Memory"}""")
        var settings = Settings(assistants = listOf(assistant))
        val storageFailure = buildEmergentMemoryTool(
            target = target,
            readSettings = { settings },
            updateSettings = { throw failure },
        )
        val storageError = runCatching { storageFailure.execute(create) }.exceptionOrNull()
        assertEquals(failure.javaClass, storageError?.javaClass)
        assertEquals(failure.message, storageError?.message)
        assertTrue(generateSequence(storageError) { it.cause }.any { it === failure })
        assertTrue(settings.lorebooks.isEmpty())
        val bindingFailure = buildEmergentMemoryTool(
            target = target.copy(bindToConversationLorebooks = true),
            readSettings = { settings },
            updateSettings = { transform -> settings = transform(settings) },
            onBindConversationLorebook = { throw failure },
        )
        val bindingError = runCatching { bindingFailure.execute(create) }.exceptionOrNull()
        assertEquals(failure.javaClass, bindingError?.javaClass)
        assertEquals(failure.message, bindingError?.message)
        assertTrue(generateSequence(bindingError) { it.cause }.any { it === failure })
        assertEquals(1, settings.lorebooks.size)
    }

    private inner class TestStore(private val memoryTarget: EmergentMemoryTarget = target) {
        var settings = Settings(assistants = listOf(assistant))
        var updates = 0
        var reads = 0
        val bound = mutableListOf<Uuid>()
        private val mutex = Mutex()
        fun tool() = buildEmergentMemoryTool(
            target = memoryTarget,
            readSettings = { mutex.withLock { reads++; settings } },
            updateSettings = { transform -> mutex.withLock { settings = transform(settings); updates++ } },
            onBindConversationLorebook = { bound += it },
        )
        suspend fun execute(input: String) = tool().execute(Json.parseToJsonElement(input))
        suspend fun create() = execute("""{"action":"create","name":" Meeting ","keywords":[" beach ","Friday","beach"," "],"content":" A and B agreed to meet. "}""")
    }
}
