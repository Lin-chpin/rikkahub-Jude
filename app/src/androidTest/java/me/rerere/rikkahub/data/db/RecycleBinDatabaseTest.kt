package me.rerere.rikkahub.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.AssistantAlbumRepository
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class RecycleBinDatabaseTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun upgradeFrom30KeepsFavoritesAndCreatesRecycleBin() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "recycle-bin-migration-${Uuid.random()}"
        try {
            helper.createDatabase(name, 30).use { old ->
                old.execSQL(
                    "INSERT INTO favorites(id,type,ref_key,ref_json,snapshot_json,created_at,updated_at) " +
                        "VALUES ('old-favorite','node','node:old:favorite','{}','',1,1)"
                )
            }
            val upgraded = AppDatabaseFactory.create(context, name)
            try {
                assertEquals(31, upgraded.openHelper.writableDatabase.version)
                assertNotNull(upgraded.favoriteDao().getByRefKey("node:old:favorite"))
                upgraded.openHelper.readableDatabase.query("SELECT COUNT(*) FROM recycle_bin").use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(0, rows.getInt(0))
                }
            } finally {
                upgraded.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun restoringConversationRestoresOnlyFavoritesRemovedWithIt() = runBlocking {
        withRepositories { database, conversations, favorites ->
            val attachmentName = "recycle-bin-test.jpg"
            val text = UIMessage.user("Keep this attachment")
            val first = text.copy(parts = text.parts + UIMessagePart.Image("file:///files/$attachmentName"))
                .toMessageNode()
            val second = UIMessage.user("Previously removed favorite").toMessageNode()
            val conversation = Conversation.ofId(Uuid.random(), Uuid.random()).copy(
                title = "Recycle bin",
                messageNodes = listOf(first, second),
            )
            conversations.insertConversation(conversation)
            val retained = checkNotNull(favorites.addNodeFavorite(NodeFavoriteTarget(conversation.id, conversation.title, first.id, first)))
            val removed = checkNotNull(favorites.addNodeFavorite(NodeFavoriteTarget(conversation.id, conversation.title, second.id, second)))
            checkNotNull(favorites.trash(removed.refKey))
            assertNotNull(conversations.getConversationById(conversation.id))
            assertNull(favorites.getByRefKey(removed.refKey))
            assertTrue(favorites.hasLiveNodeFavoriteSource(conversation.id, first.id))

            val trash = checkNotNull(conversations.trashConversation(conversation.id, conversation.title))
            assertNull(conversations.getConversationById(conversation.id))
            assertNull(favorites.getByRefKey(retained.refKey))
            assertFalse(favorites.hasLiveNodeFavoriteSource(conversation.id, first.id))
            assertTrue(database.messageNodeDao().hasAttachmentReference(attachmentName, attachmentName))

            val restored = checkNotNull(conversations.restoreTrashedConversation(trash.id))
            assertEquals(conversation.id, restored.id)
            assertEquals(conversation.messageNodes, restored.messageNodes)
            assertEquals(retained, favorites.getByRefKey(retained.refKey))
            assertNull(favorites.getByRefKey(removed.refKey))
            assertTrue(favorites.hasLiveNodeFavoriteSource(conversation.id, first.id))
        }
    }

    @Test
    fun legacyOrphansAreHiddenWhileTheirRecordsRemainAvailableForRestore() = runBlocking {
        withRepositories { database, conversations, favorites ->
            val node = UIMessage.user("Favorite with an older snapshot").toMessageNode()
            val conversation = Conversation.ofId(Uuid.random(), Uuid.random()).copy(messageNodes = listOf(node))
            conversations.insertConversation(conversation)
            val favorite = checkNotNull(favorites.addNodeFavorite(NodeFavoriteTarget(conversation.id, "", node.id, node)))
                .copy(snapshotJson = """{"archivedNode":{}}""")
            favorites.upsert(favorite)

            val visible = favorites.listNodeFavoritesWithLiveConversation().produceIn(this)
            try {
                assertEquals(listOf(favorite), withTimeout(5_000) { visible.receive() })
                assertTrue(favorites.hasLiveNodeFavoriteSource(conversation.id, node.id))

                // Simulate a legacy cleanup that deleted the conversation alone.
                database.conversationDao().deleteById(conversation.id.toString())
                assertEquals(emptyList<Any>(), withTimeout(5_000) { visible.receive() })
                assertEquals(favorite, favorites.getByRefKey(favorite.refKey))
                assertFalse(favorites.hasLiveNodeFavoriteSource(conversation.id, node.id))

                conversations.insertConversation(conversation)
                assertEquals(listOf(favorite), withTimeout(5_000) { visible.receive() })
                assertTrue(favorites.hasLiveNodeFavoriteSource(conversation.id, node.id))
            } finally {
                visible.cancel()
            }
        }
    }

    @Test
    fun deletingAssistantOwnedHistoryRemovesOnlyItsFavorites() = runBlocking {
        withRepositories { _, conversations, favorites ->
            val node = UIMessage.user("Old assistant's favorite").toMessageNode()
            val otherNode = UIMessage.user("Different conversation's favorite").toMessageNode()
            val owner = Uuid.random()
            val conversation = Conversation.ofId(Uuid.random(), owner).copy(messageNodes = listOf(node))
            val other = Conversation.ofId(Uuid.random(), Uuid.random()).copy(messageNodes = listOf(otherNode))
            conversations.insertConversation(conversation)
            conversations.insertConversation(other)
            val removed = checkNotNull(favorites.addNodeFavorite(NodeFavoriteTarget(conversation.id, "", node.id, node)))
            val retained = checkNotNull(favorites.addNodeFavorite(NodeFavoriteTarget(other.id, "", otherNode.id, otherNode)))

            assertEquals(1, conversations.deleteOwnedConversation(conversation.id.toString(), owner.toString()))
            assertNull(conversations.getConversationById(conversation.id))
            assertNull(favorites.getByRefKey(removed.refKey))
            assertEquals(retained, favorites.getByRefKey(retained.refKey))
        }
    }

    @Test
    fun restoringFavoriteLeavesConversationIntact() = runBlocking {
        withRepositories { _, conversations, favorites ->
            val node = UIMessage.user("Favorite only").toMessageNode()
            val conversation = Conversation.ofId(Uuid.random(), Uuid.random()).copy(messageNodes = listOf(node))
            conversations.insertConversation(conversation)
            val favorite = checkNotNull(favorites.addNodeFavorite(NodeFavoriteTarget(conversation.id, conversation.title, node.id, node)))
            val trash = checkNotNull(favorites.trash(favorite.refKey))

            assertEquals(listOf(node), conversations.getConversationById(conversation.id)?.messageNodes)
            assertNull(favorites.getByRefKey(favorite.refKey))
            assertEquals(favorite, favorites.restoreTrashed(trash.id))
            assertEquals(favorite, favorites.getByRefKey(favorite.refKey))
            assertEquals(listOf(node), conversations.getConversationById(conversation.id)?.messageNodes)
        }
    }

    @Test
    fun missingNodeDoesNotConsumeFavoriteRestoreEntry() = runBlocking {
        withRepositories { database, conversations, favorites ->
            val target = UIMessage.user("Favorite target").toMessageNode()
            val retained = UIMessage.user("Keep the conversation").toMessageNode()
            val conversation = Conversation.ofId(Uuid.random(), Uuid.random())
                .copy(messageNodes = listOf(target, retained))
            conversations.insertConversation(conversation)
            val favorite = checkNotNull(favorites.addNodeFavorite(NodeFavoriteTarget(
                conversation.id, conversation.title, target.id, target,
            )))
            val trash = checkNotNull(favorites.trash(favorite.refKey))
            database.messageNodeDao().deleteById(target.id.toString())

            assertNull(favorites.restoreTrashed(trash.id))
            assertNull(favorites.getByRefKey(favorite.refKey))
            assertNotNull(database.recycleBinDao().getById(trash.id))
            assertEquals(listOf(retained), conversations.getConversationById(conversation.id)?.messageNodes)
        }
    }

    @Test
    fun restoresConversationLargerThanOneCursorWindow() = runBlocking {
        withRepositories { _, conversations, _ ->
            val nodes = List(32) { index ->
                UIMessage.user("$index " + "安好🙂".repeat(12_000)).toMessageNode()
            }
            val conversation = Conversation.ofId(Uuid.random(), Uuid.random()).copy(messageNodes = nodes)
            conversations.insertConversation(conversation)
            val trash = checkNotNull(conversations.trashConversation(conversation.id, "Long conversation"))

            val restored = checkNotNull(conversations.restoreTrashedConversation(trash.id))
            assertEquals(nodes, restored.messageNodes)
        }
    }

    private suspend fun withRepositories(
        block: suspend (AppDatabase, ConversationRepository, FavoriteRepository) -> Unit,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "recycle-bin-${Uuid.random()}"
        val database = AppDatabaseFactory.create(context, name)
        val scope = AppScope()
        val stoppedWorker = CoroutineScope(Job().apply { cancel() })
        try {
            val files = FilesManager(
                context,
                FilesRepository(database.managedFileDao()),
                scope,
                AssistantAlbumRepository(database.messageNodeDao()),
            )
            val conversations = ConversationRepository(
                database.conversationDao(),
                database.messageNodeDao(),
                database.favoriteDao(),
                database,
                files,
                MessageFtsManager(database, stoppedWorker),
            )
            block(database, conversations, FavoriteRepository(database))
        } finally {
            scope.cancel()
            database.close()
            context.deleteDatabase(name)
        }
    }
}
