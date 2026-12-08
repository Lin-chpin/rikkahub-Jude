package me.rerere.rikkahub.data.db

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.AssistantAlbumRepository
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class MessageFtsPersistenceTest {
    @Test
    fun mainRowsCommitWithWorkerStoppedAndNewWorkerReplaysPendingChanges() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "message-fts-${Uuid.random()}"
        try {
            val conversation = Conversation.ofId(Uuid.random(), Uuid.random()).copy(
                title = "Search sample",
                messageNodes = listOf(UIMessage.user("tangerine").toMessageNode()),
            )
            val addition = UIMessage.assistant("blueberry").toMessageNode()
            val id = conversation.id.toString()
            val stopped = Job().apply { cancel() }
            withTestDatabase(context, name) { database ->
                val repository = repository(context, database, CoroutineScope(stopped))
                val baseline = repository.insertConversation(conversation)
                assertEquals(listOf(conversation.messageNodes.single().id.toString()), repository.searchMessages("tangerine").map { it.nodeId })
                val appended = conversation.copy(messageNodes = conversation.messageNodes + addition)
                val committed = repository.appendMessageNode(appended, addition, baseline)
                val edited = appended.copy(messageNodes = listOf(addition))
                repository.updateConversation(edited, committed)

                assertEquals(listOf(addition.id.toString()), database.messageNodeDao().getNodesOfConversation(id).map { it.id })
                assertNotNull(database.messageFtsPendingDao().get(id))
                database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM message_fts WHERE node_id = ?", arrayOf(addition.id.toString())).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(0, it.getInt(0))
                }
            }

            val worker = Job()
            withTestDatabase(context, name) { database ->
                val repository = repository(context, database, CoroutineScope(worker + Dispatchers.IO))
                try {
                    withTimeout(10_000) { database.messageFtsPendingDao().observePending().first { !it } }
                    assertTrue(repository.searchMessages("tangerine").isEmpty())
                    assertEquals(listOf(addition.id.toString()), repository.searchMessages("blueberry").map { it.nodeId })
                } finally {
                    worker.cancelAndJoin()
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun corruptConversationDoesNotBlockOtherRestoreJobsOrSearch() = runBlocking {
        withStoppedWorker { database, repository ->
            val original = conversation("018f0000-0000-0000-8000-000000000001", "former")
            val broken = conversation("018f0000-0000-0000-8000-000000000002", "tangerine")
            val healthy = conversation("018f0000-0000-0000-8000-000000000003", "blueberry")
            repository.insertConversation(original)
            assertEquals(1, repository.searchMessages("former").size)
            repository.replaceAllConversations(listOf(broken, healthy))
            val brokenId = broken.id.toString()
            val nodes = database.messageNodeDao()
            val row = nodes.getNodesOfConversation(brokenId).single()
            nodes.update(row.copy(messages = "[invalid"))

            assertEquals(listOf(healthy.id.toString()), repository.searchMessages("blueberry").map { it.conversationId })
            assertTrue(repository.searchMessages("former").isEmpty())
            assertNotNull(database.messageFtsPendingDao().get(brokenId))
            assertNull(database.messageFtsPendingDao().get(healthy.id.toString()))

            nodes.update(row)
            assertEquals(listOf(brokenId), repository.searchMessages("tangerine").map { it.conversationId })
            assertNull(database.messageFtsPendingDao().get(brokenId))
            val reportedProgress = mutableListOf<Pair<Int, Int>>()
            repository.rebuildAllIndexes { current, total ->
                assertTrue(!database.inTransaction())
                reportedProgress.add(current to total)
            }
            assertEquals(listOf(1 to 2, 2 to 2), reportedProgress)
            assertEquals(1, repository.searchMessages("blueberry").size)
        }
    }

    @Test
    fun editingAnIndexedNodeReplacesOnlyThatNodesSearchEntries() = runBlocking {
        withStoppedWorker { database, repository ->
            val seed = conversation("018f0000-0000-0000-8000-000000000001", "tangerine")
            val first = seed.messageNodes.single()
            val neighbor = UIMessage.assistant("blueberry").toMessageNode()
            val initial = seed.copy(messageNodes = seed.messageNodes + neighbor)
            val baseline = repository.insertConversation(initial)
            assertEquals(listOf(first.id.toString()), repository.searchMessages("tangerine").map { it.nodeId })
            assertEquals(listOf(neighbor.id.toString()), repository.searchMessages("blueberry").map { it.nodeId })
            assertNull(database.messageFtsPendingDao().get(initial.id.toString()))

            val updated = first.copy(messages = listOf(UIMessage.user("grape")))
            repository.updateConversation(initial.copy(messageNodes = listOf(updated, neighbor)), baseline)
            assertNotNull(database.messageFtsPendingDao().get(initial.id.toString())?.nodeChanges)

            assertTrue(repository.searchMessages("tangerine").isEmpty())
            assertEquals(listOf(updated.id.toString()), repository.searchMessages("grape").map { it.nodeId })
            assertEquals(listOf(neighbor.id.toString()), repository.searchMessages("blueberry").map { it.nodeId })
            assertNull(database.messageFtsPendingDao().get(initial.id.toString()))
        }
    }

    @Test
    fun appendWithPreRestoreBaselineUsesTheFullSynchronizationPath() = runBlocking {
        withStoppedWorker { _, repository ->
            val before = conversation("018f0000-0000-0000-8000-000000000001", "tangerine")
            val baseline = repository.insertConversation(before)
            val originalNode = before.messageNodes.single()
            val restored = before.copy(messageNodes = listOf(originalNode.copy(messages = listOf(UIMessage.user("grape")))))
            repository.replaceAllConversations(listOf(restored))

            val addition = UIMessage.assistant("blueberry").toMessageNode()
            val appended = before.copy(messageNodes = before.messageNodes + addition)
            repository.appendMessageNode(appended, addition, baseline)

            assertEquals(appended.messageNodes, repository.getConversationById(before.id)?.messageNodes)
            assertEquals(1, repository.searchMessages("tangerine").size)
            assertEquals(1, repository.searchMessages("blueberry").size)
            assertTrue(repository.searchMessages("grape").isEmpty())
        }
    }

    private suspend fun withTestDatabase(context: Context, name: String, block: suspend (AppDatabase) -> Unit) {
        val database = AppDatabaseFactory.create(context, name)
        try {
            block(database)
        } finally {
            database.close()
        }
    }

    private suspend fun withStoppedWorker(block: suspend (AppDatabase, ConversationRepository) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "message-fts-${Uuid.random()}"
        val stopped = Job().apply { cancel() }
        try {
            withTestDatabase(context, name) { database ->
                block(database, repository(context, database, CoroutineScope(stopped)))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun conversation(id: String, text: String) = Conversation.ofId(Uuid.parse(id), Uuid.random()).copy(
        title = "Search sample",
        messageNodes = listOf(UIMessage.user(text).toMessageNode()),
    )

    private fun repository(context: Context, database: AppDatabase, worker: CoroutineScope): ConversationRepository {
        val files = FilesManager(
            context, FilesRepository(database.managedFileDao()), AppScope(),
            AssistantAlbumRepository(database.messageNodeDao()),
        )
        return ConversationRepository(
            database.conversationDao(),
            database.messageNodeDao(),
            database.favoriteDao(),
            database,
            files,
            MessageFtsManager(database, worker),
        )
    }
}
