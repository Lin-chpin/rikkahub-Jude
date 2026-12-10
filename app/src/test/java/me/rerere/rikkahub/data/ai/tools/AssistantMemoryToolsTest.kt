package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MemoryScope
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class AssistantMemoryToolsTest {
    @Test
    fun `real tool CRUD always writes assistant scope even with legacy scope switches`() = runBlocking {
        for ((global, conversation) in listOf(false to false, true to false, false to true, true to true)) {
            val assistant = Assistant(enableMemory = true, useGlobalMemory = global, useConversationMemory = conversation)
            val dao = InMemoryMemoryDAO()
            val repository = MemoryRepository(dao)
            val otherScopes = listOf(MemoryScope.Global, MemoryScope.conversation(Uuid.random()), MemoryScope.assistant(Uuid.random()))
            val others = otherScopes.map { scope -> repository.addMemory(scope, "other memory") }
            val tool = buildAssistantMemoryTools(Json, assistant, repository).single()

            val output = tool.execute(Json.parseToJsonElement("""{"action":"create","content":"preferred name"}"""))
            val created = repository.getMemories(MemoryScope.assistant(assistant.id)).single()
            assertTrue((output.single() as UIMessagePart.Text).text.contains("preferred name"))
            assertEquals(assistant.id.toString(), dao.getAllMemories().single { it.id == created.id }.assistantId)

            tool.execute(Json.parseToJsonElement("""{"action":"edit","id":${created.id},"content":"updated name"}"""))
            assertEquals("updated name", repository.getMemories(MemoryScope.assistant(assistant.id)).single().content)
            assertEquals(assistant.id.toString(), dao.getAllMemories().single { it.id == created.id }.assistantId)

            tool.execute(Json.parseToJsonElement("""{"action":"delete","id":${created.id}}"""))
            assertTrue(repository.getMemories(MemoryScope.assistant(assistant.id)).isEmpty())
            otherScopes.zip(others).forEach { (scope, memory) ->
                assertEquals(listOf(memory), repository.getMemories(scope))
            }
        }
    }

    @Test
    fun `assistant tool cannot edit or delete memories owned by other scopes`() = runBlocking {
        val assistant = Assistant(enableMemory = true, useGlobalMemory = true, useConversationMemory = true)
        val dao = InMemoryMemoryDAO()
        val repository = MemoryRepository(dao)
        val tool = buildAssistantMemoryTools(Json, assistant, repository).single()
        val foreignScopes = listOf(MemoryScope.Global, MemoryScope.conversation(Uuid.random()), MemoryScope.assistant(Uuid.random()))
        for (scope in foreignScopes) {
            val foreign = repository.addMemory(scope, "private fact")
            val error = runCatching {
                tool.execute(Json.parseToJsonElement("""{"action":"edit","id":${foreign.id},"content":"wrong owner"}"""))
            }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertTrue(error?.message.orEmpty().contains("not found in the requested scope"))
            assertEquals(listOf(foreign), repository.getMemories(scope))
            tool.execute(Json.parseToJsonElement("""{"action":"delete","id":${foreign.id}}"""))
            assertEquals(listOf(foreign), repository.getMemories(scope))
        }
        assertTrue(repository.getMemories(MemoryScope.assistant(assistant.id)).isEmpty())
    }

    @Test
    fun `disabled long term memory exposes no mutation tool despite legacy flags`() = runBlocking {
        val assistant = Assistant(enableMemory = false, useGlobalMemory = true, useConversationMemory = true)
        val dao = InMemoryMemoryDAO()
        val repository = MemoryRepository(dao)
        val existing = repository.addMemory(MemoryScope.assistant(assistant.id), "saved fact")

        assertTrue(buildAssistantMemoryTools(Json, assistant, repository).isEmpty())
        assertEquals(listOf(existing), repository.getMemories(MemoryScope.assistant(assistant.id)))
    }

    private class InMemoryMemoryDAO : MemoryDAO {
        private val rows = MutableStateFlow<List<MemoryEntity>>(emptyList())
        private var nextId = 1

        override fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>> =
            rows.map { memories -> memories.filter { it.assistantId == assistantId } }

        override suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity> =
            rows.value.filter { it.assistantId == assistantId }

        override fun getAllMemoriesFlow(): Flow<List<MemoryEntity>> = rows

        override suspend fun getAllMemories(): List<MemoryEntity> = rows.value

        override suspend fun getMemoryByIdInScope(id: Int, scopeId: String): MemoryEntity? =
            rows.value.singleOrNull { it.id == id && it.assistantId == scopeId }

        override suspend fun insertMemory(memory: MemoryEntity): Long {
            val id = nextId++
            rows.value = rows.value + memory.copy(id = id)
            return id.toLong()
        }

        override suspend fun updateMemory(memory: MemoryEntity) {
            check(rows.value.any { it.id == memory.id })
            rows.value = rows.value.map { if (it.id == memory.id) memory else it }
        }

        override suspend fun deleteMemoryInScope(id: Int, scopeId: String): Int {
            val existing = rows.value
            rows.value = existing.filterNot { it.id == id && it.assistantId == scopeId }
            return existing.size - rows.value.size
        }

        override suspend fun deleteMemoriesOfAssistant(assistantId: String) {
            rows.value = rows.value.filterNot { it.assistantId == assistantId }
        }
    }
}
