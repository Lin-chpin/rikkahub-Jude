package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.RecycleBinEntity
import me.rerere.rikkahub.data.db.entity.RecycleBinEntry

@Dao
interface RecycleBinDAO {
    @Query(
        """
        SELECT id, kind, title, deleted_at AS deletedAt,
            conversation_id AS conversationId, assistant_id AS assistantId
        FROM recycle_bin
        ORDER BY deleted_at DESC, id DESC
        """
    )
    fun listEntries(): Flow<List<RecycleBinEntry>>

    @Query("SELECT id, kind, title, deleted_at AS deletedAt, conversation_id AS conversationId, assistant_id AS assistantId FROM recycle_bin WHERE id = :id")
    suspend fun getEntry(id: String): RecycleBinEntry?

    @Query("SELECT id FROM recycle_bin")
    suspend fun getIds(): List<String>

    @Query("SELECT id FROM recycle_bin WHERE assistant_id = :assistantId")
    suspend fun getForAssistant(assistantId: String): List<String>

    @Query("SELECT id FROM recycle_bin WHERE conversation_id = :conversationId AND kind = 'favorite'")
    suspend fun getFavoritesForConversation(conversationId: String): List<String>

    @Query("SELECT length(snapshot_json) FROM recycle_bin WHERE id = :id")
    suspend fun getSnapshotLength(id: String): Int

    @Query("SELECT substr(snapshot_json, :offset, 131072) FROM recycle_bin WHERE id = :id")
    suspend fun getSnapshotChunk(id: String, offset: Int): String

    @Transaction
    suspend fun getById(id: String): RecycleBinEntity? {
        val entry = getEntry(id) ?: return null
        val length = getSnapshotLength(id)
        val content = StringBuilder()
        // Read large conversations in bounded CursorWindow rows. SQLite offsets count code points.
        for (offset in 1..length step 131072) {
            content.append(getSnapshotChunk(id, offset))
        }
        return RecycleBinEntity(
            entry.id, entry.kind, entry.title, entry.deletedAt, entry.conversationId,
            entry.assistantId, content.toString(),
        )
    }

    @Insert
    suspend fun insert(entry: RecycleBinEntity)

    @Query("DELETE FROM recycle_bin WHERE id = :id")
    suspend fun deleteById(id: String): Int

    @Query("DELETE FROM recycle_bin WHERE assistant_id = :assistantId")
    suspend fun deleteForAssistant(assistantId: String): Int
}
