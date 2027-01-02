package me.rerere.rikkahub.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.repository.LightConversationEntity

@Dao
interface ConversationDAO {
    @Query("SELECT assistant_id FROM conversationentity WHERE id = :id")
    suspend fun ownerOf(id: String): String?

    @Query("SELECT assistant_id FROM conversationentity WHERE id = :id")
    fun observeOwner(id: String): Flow<String?>

    @Query("""
        SELECT c.id, c.assistant_id AS assistantId FROM conversationentity AS c
        WHERE c.id IN (:ids)
          AND EXISTS (SELECT 1 FROM message_node AS n WHERE n.conversation_id = c.id)
    """)
    suspend fun nonEmptyConversationOwners(ids: List<String>): List<ConversationOwner>

    @Query("SELECT id FROM conversationentity WHERE assistant_id IN (:owners) ORDER BY update_at DESC, id DESC LIMIT 1")
    suspend fun latestUpdatedId(owners: List<String>): String?

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfAssistant(assistantId: String): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt FROM conversationentity WHERE assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfAssistantPaging(assistantId: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT id FROM conversationentity WHERE assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC LIMIT 1")
    suspend fun mostRecentId(assistantId: String): String?

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt FROM conversationentity WHERE assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC LIMIT :limit")
    suspend fun recentSummaries(assistantId: String, limit: Int): List<LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE id = :id")
    suspend fun getConversationById(id: String): ConversationEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM conversationentity WHERE id = :id)")
    suspend fun existsById(id: String): Boolean

    @Query("SELECT id FROM conversationentity WHERE instr(lorebook_ids, :quotedBookId) > 0")
    suspend fun getConversationIdsUsingLorebook(quotedBookId: String): List<String>

    @Insert
    suspend fun insert(conversation: ConversationEntity)

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Query("DELETE FROM conversationentity WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM conversationentity")
    suspend fun deleteAll()

    @Query("SELECT * FROM conversationentity WHERE is_pinned = 1 ORDER BY update_at DESC")
    fun getPinnedConversations(): Flow<List<ConversationEntity>>

    @Query("UPDATE conversationentity SET is_pinned = :isPinned WHERE id = :id")
    suspend fun updatePinStatus(id: String, isPinned: Boolean)

    @Query("UPDATE conversationentity SET update_at = :updated, suggestions = :suggestions WHERE id = :id")
    suspend fun updateActivity(id: String, updated: Long, suggestions: String): Int

    @Query("""
        UPDATE conversationentity SET title = :title, assistant_id = :owner, is_pinned = :pinned,
            create_at = :created, update_at = :updated, suggestions = :suggestions,
            custom_system_prompt = :prompt, mode_injection_ids = :modes, lorebook_ids = :books
        WHERE id = :id
    """)
    suspend fun updateDetails(
        id: String, title: String, owner: String, pinned: Boolean, created: Long, updated: Long,
        suggestions: String, prompt: String, modes: String, books: String,
    ): Int

    @Query("SELECT COUNT(*) FROM conversationentity")
    suspend fun countAll(): Int

    @Query(
        "SELECT strftime('%Y-%m-%d', create_at/1000, 'unixepoch', 'localtime') AS day, " +
            "COUNT(*) AS count " +
            "FROM conversationentity " +
            "WHERE create_at >= :startMillis " +
            "GROUP BY day"
    )
    suspend fun getConversationCountPerDay(startMillis: Long): List<ConversationDayCount>
}

data class ConversationDayCount(val day: String, val count: Int)

data class ConversationOwner(val id: String, val assistantId: String)
