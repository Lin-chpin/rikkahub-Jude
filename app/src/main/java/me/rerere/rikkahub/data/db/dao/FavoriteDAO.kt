package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.FavoriteEntity

@Dao
interface FavoriteDAO {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(favorite: FavoriteEntity)

    @Query("SELECT * FROM favorites ORDER BY created_at DESC")
    fun listAll(): Flow<List<FavoriteEntity>>

    @Query("SELECT * FROM favorites WHERE type = :type ORDER BY created_at DESC")
    fun listByType(type: String): Flow<List<FavoriteEntity>>

    // Observe both tables so older orphaned favorites stay hidden without discarding their stored snapshots.
    @Query(
        """
        SELECT f.* FROM favorites f
        WHERE f.type = :type AND f.ref_key LIKE 'node:%:%'
            AND EXISTS (
                SELECT 1 FROM conversationentity c
                WHERE c.id = substr(f.ref_key, 6, instr(substr(f.ref_key, 6), ':') - 1)
            )
        ORDER BY f.created_at DESC
        """
    )
    fun listNodeFavoritesWithLiveConversation(type: String): Flow<List<FavoriteEntity>>

    @Query(
        """
        SELECT EXISTS (
            SELECT 1 FROM message_node n
            JOIN conversationentity c ON c.id = n.conversation_id
            JOIN favorites f ON f.ref_key = 'node:' || n.conversation_id || ':' || n.id
            WHERE n.id = :nodeId AND n.conversation_id = :conversationId AND f.type = :type
        )
        """
    )
    suspend fun hasLiveNodeFavoriteSource(type: String, conversationId: String, nodeId: String): Boolean

    @Query("SELECT ref_key FROM favorites WHERE type = :type")
    suspend fun getRefKeysByType(type: String): List<String>

    @Query("SELECT substr(ref_key, length('node:' || :conversationId || ':') + 1) FROM favorites WHERE ref_key LIKE 'node:' || :conversationId || ':%'")
    suspend fun getFavoriteNodeIdsOfConversation(conversationId: String): List<String>

    @Query("SELECT * FROM favorites WHERE ref_key LIKE 'node:' || :conversationId || ':%'")
    suspend fun getForConversation(conversationId: String): List<FavoriteEntity>

    @Query("SELECT COUNT(*) FROM favorites WHERE ref_key LIKE 'node:' || :conversationId || ':%'")
    suspend fun countForConversation(conversationId: String): Int

    @Query("DELETE FROM favorites WHERE ref_key LIKE 'node:' || :conversationId || ':%'")
    suspend fun deleteForConversation(conversationId: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun restoreMissing(favorites: List<FavoriteEntity>)

    @Query("SELECT * FROM favorites WHERE ref_key = :refKey LIMIT 1")
    suspend fun getByRefKey(refKey: String): FavoriteEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM favorites WHERE ref_key = :refKey)")
    suspend fun existsByRefKey(refKey: String): Boolean

    @Query("DELETE FROM favorites WHERE ref_key = :refKey")
    suspend fun deleteByRefKey(refKey: String): Int

    @Query("DELETE FROM favorites WHERE id = :id")
    suspend fun deleteById(id: String): Int
}
