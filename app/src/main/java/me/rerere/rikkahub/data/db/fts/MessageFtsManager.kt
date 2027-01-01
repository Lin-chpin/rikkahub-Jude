package me.rerere.rikkahub.data.db.fts

import android.util.Log
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageFtsPendingEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.utils.JsonInstant
import java.time.Instant

data class MessageSearchResult(
    val nodeId: String,
    val messageId: String,
    val conversationId: String,
    val title: String,
    val updateAt: Instant,
    val snippet: String,
)

private const val TAG = "MessageFtsManager"
private const val ALL_CONVERSATIONS = ""
private const val REBUILD_CLEARED_CONVERSATION = ""
private const val NODE_READ_PAGE_SIZE = 64

class MessageFtsManager(private val database: AppDatabase, scope: CoroutineScope) {
    private val db get() = database.openHelper.writableDatabase
    private val pending = database.messageFtsPendingDao()
    private val conversations = database.conversationDao()
    private val nodes = database.messageNodeDao()
    private val indexingMutex = Mutex()

    init {
        scope.launch(Dispatchers.IO) {
            // Room publishes the outbox invalidation after the conversation transaction commits.
            pending.observePending().collect { hasWork ->
                if (hasWork) {
                    try {
                        drainPending()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(TAG, "Index update failed: ${error.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    // Call these enqueue methods in the same Room transaction as the corresponding source writes.
    internal suspend fun enqueueUpdate(conversationId: String, changes: MessageFtsChanges) {
        if (changes.isEmpty || pending.get(ALL_CONVERSATIONS) != null) return
        val previous = pending.get(conversationId)
        if (previous != null && previous.nodeChanges.isNullOrEmpty()) return
        val merged = if (previous == null) changes else previous.decodeChanges()?.merge(changes)
        pending.put(MessageFtsPendingEntity(conversationId, merged?.let(JsonInstant::encodeToString)))
    }

    internal suspend fun enqueueConversation(conversationId: String) {
        if (pending.get(ALL_CONVERSATIONS) == null) {
            pending.put(MessageFtsPendingEntity(conversationId, nodeChanges = null))
        }
    }

    internal suspend fun enqueueAll() {
        pending.clear()
        pending.put(MessageFtsPendingEntity(ALL_CONVERSATIONS, nodeChanges = null))
    }

    internal suspend fun flushForCleanup() {
        drainPending()
        check(pending.getConversationIds().isEmpty()) { "Search indexing is incomplete" }
        database.withTransaction {
            db.execSQL("DELETE FROM message_fts WHERE conversation_id NOT IN (SELECT id FROM conversationentity)")
        }
    }

    private suspend fun drainPending(
        rebuild: Boolean = false,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ) = indexingMutex.withLock {
        if (rebuild || pending.get(ALL_CONVERSATIONS) != null) {
            val reset = runIndexTransaction {
                db.execSQL("DELETE FROM message_fts")
                pending.clear()
                pending.enqueueEveryConversation(REBUILD_CLEARED_CONVERSATION)
            }
            if (!reset) return@withLock
        }

        // Snapshot the queue once. A failed item stays durable without starving later conversations.
        val ids = pending.getConversationIds().filterNot { it == ALL_CONVERSATIONS }
        ids.forEachIndexed { index, id ->
            runIndexTransaction {
                val work = pending.get(id) ?: return@runIndexTransaction
                updateConversation(work)
                pending.remove(id)
            }
            onProgress(index + 1, ids.size)
        }
    }

    internal suspend fun rebuildAllIndexes(onProgress: (Int, Int) -> Unit) =
        drainPending(rebuild = true, onProgress = onProgress)

    private suspend fun runIndexTransaction(update: suspend () -> Unit): Boolean = try {
        database.withTransaction(update)
        true
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.w(TAG, "Index update failed: ${error.javaClass.simpleName}")
        false
    }

    private suspend fun updateConversation(work: MessageFtsPendingEntity) {
        val sqlite = db
        val conversationId = work.conversationId
        val conversation = conversations.getConversationById(conversationId)
        if (work.nodeChanges == REBUILD_CLEARED_CONVERSATION) {
            conversation?.let { indexAllNodes(sqlite, it) }
            return
        }
        val changes = work.decodeChanges()
        val replaceConversation = conversation == null || changes == null ||
            (changes.touched.size > MESSAGE_FTS_DELETE_BATCH_SIZE &&
                changes.replaceConversation(nodes.countOfConversation(conversationId)))
        if (replaceConversation) {
            sqlite.execSQL("DELETE FROM message_fts WHERE conversation_id = ?", arrayOf(conversationId))
            conversation?.let { indexAllNodes(sqlite, it) }
            return
        }

        checkNotNull(conversation)
        checkNotNull(changes)
        // FTS metadata columns are unindexed. Scan once per batch instead of once per node.
        changes.touched.chunked(MESSAGE_FTS_DELETE_BATCH_SIZE).forEach { batch ->
            val placeholders = List(batch.size) { "?" }.joinToString()
            sqlite.execSQL(
                "DELETE FROM message_fts WHERE conversation_id = ? AND node_id IN ($placeholders)",
                (listOf(conversationId) + batch).toTypedArray(),
            )
        }
        (changes.added + changes.touched).chunked(NODE_READ_PAGE_SIZE).forEach { batch ->
            nodes.getNodesByIds(conversationId, batch).forEach { node ->
                indexNode(sqlite, conversation, node)
            }
        }
    }

    private suspend fun indexAllNodes(sqlite: SupportSQLiteDatabase, conversation: ConversationEntity) {
        var offset = 0
        while (true) {
            val page = nodes.getNodesOfConversationPaged(conversation.id, NODE_READ_PAGE_SIZE, offset)
            page.forEach { indexNode(sqlite, conversation, it) }
            if (page.size < NODE_READ_PAGE_SIZE) return
            offset += page.size
        }
    }

    // Chat search needs every candidate in this window, not the top global matches.
    internal suspend fun historyNodeIds(id: String, keyword: String): List<String>? = withContext(Dispatchers.IO) {
        if (keyword.isBlank()) return@withContext emptyList()
        try {
            if (pending.get(ALL_CONVERSATIONS) != null || pending.get(id) != null) return@withContext null
            db.query(
                "SELECT DISTINCT node_id FROM message_fts WHERE text MATCH jieba_query(?) AND conversation_id = ?",
                arrayOf(keyword, id),
            ).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: android.database.SQLException) {
            null
        }
    }

    suspend fun search(keyword: String): List<MessageSearchResult> = withContext(Dispatchers.IO) {
        // Explicit searches catch up when possible. An unfinished index must not expose stale snippets.
        drainPending()
        val results = mutableListOf<MessageSearchResult>()
        val cursor = db.query(
            """
            SELECT message_fts.node_id, message_fts.message_id, message_fts.conversation_id,
                   conversationentity.title, conversationentity.update_at,
                   simple_snippet(message_fts, 0, '[', ']', '...', 30) AS snippet
            FROM message_fts
            JOIN conversationentity ON conversationentity.id = message_fts.conversation_id
            WHERE message_fts.text MATCH jieba_query(?)
              AND NOT EXISTS (
                  SELECT 1 FROM message_fts_pending
                  WHERE conversation_id IN ('', message_fts.conversation_id)
              )
            ORDER BY message_fts.rank, conversationentity.update_at DESC
            LIMIT 50
            """.trimIndent(),
            arrayOf(keyword)
        )
        cursor.use {
            while (it.moveToNext()) {
                results.add(
                    MessageSearchResult(
                        nodeId = it.getString(0),
                        messageId = it.getString(1),
                        conversationId = it.getString(2),
                        title = it.getString(3),
                        updateAt = Instant.ofEpochMilli(it.getLong(4)),
                        snippet = it.getString(5),
                    )
                )
            }
        }
        results
    }

    private fun indexNode(
        database: SupportSQLiteDatabase,
        conversation: ConversationEntity,
        node: MessageNodeEntity,
    ) {
        val messages = JsonInstant.decodeFromString<List<UIMessage>>(node.messages)
        messages.forEach { message ->
            val text = message.extractFtsText()
            if (text.isNotBlank()) {
                database.execSQL(
                    "INSERT INTO message_fts(text, node_id, message_id, conversation_id, title, update_at) VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf(
                        text,
                        node.id,
                        message.id.toString(),
                        conversation.id,
                        conversation.title,
                        conversation.updateAt.toString(),
                    )
                )
            }
        }
    }
}

private fun MessageFtsPendingEntity.decodeChanges(): MessageFtsChanges? = try {
    nodeChanges?.let { JsonInstant.decodeFromString<MessageFtsChanges>(it) }
} catch (_: IllegalArgumentException) {
    null
}

private fun UIMessage.extractFtsText(): String =
    parts.filterIsInstance<UIMessagePart.Text>()
        .joinToString("\n") { it.text }
        .take(10_000)
