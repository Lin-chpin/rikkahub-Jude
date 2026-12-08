package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.MessageFtsPendingEntity

@Dao
interface MessageFtsPendingDAO {
    @Query("SELECT EXISTS(SELECT 1 FROM message_fts_pending)")
    fun observePending(): Flow<Boolean>

    @Query("SELECT conversation_id FROM message_fts_pending ORDER BY rowid")
    suspend fun getConversationIds(): List<String>

    @Query("SELECT * FROM message_fts_pending WHERE conversation_id = :conversationId")
    suspend fun get(conversationId: String): MessageFtsPendingEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(pending: MessageFtsPendingEntity)

    @Query("DELETE FROM message_fts_pending WHERE conversation_id = :conversationId")
    suspend fun remove(conversationId: String)

    @Query("DELETE FROM message_fts_pending")
    suspend fun clear()

    @Query("INSERT INTO message_fts_pending (conversation_id, node_changes) SELECT id, :nodeChanges FROM ConversationEntity")
    suspend fun enqueueEveryConversation(nodeChanges: String)
}
