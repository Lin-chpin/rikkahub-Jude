package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.MemoryEntity

@Dao
interface MemoryDAO {
    // A user edit during the merge request invalidates the model's comparison, even on insert.
    @Transaction
    suspend fun commitCompressionMemory(scopeId: String, expected: Set<MemoryEntity>, value: MemoryEntity): Int? {
        if (value.assistantId != scopeId || getMemoriesOfAssistant(scopeId).toSet() != expected) return null
        if (expected.any { it.content.trim() == value.content.trim() }) return null
        if (value.id == 0) return insertMemory(value).toInt()
        if (expected.none { it.id == value.id }) return null
        updateMemory(value)
        return value.id
    }

    @Query("DELETE FROM memoryentity WHERE id = :id AND assistant_id = :scopeId AND content = :expected")
    suspend fun undoCompressionInsert(id: Int, scopeId: String, expected: String): Int

    @Query("UPDATE memoryentity SET content = :restored WHERE id = :id AND assistant_id = :scopeId AND content = :expected")
    suspend fun undoCompressionUpdate(id: Int, scopeId: String, expected: String, restored: String): Int

    @Query("SELECT * FROM memoryentity WHERE assistant_id = :assistantId")
    fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memoryentity WHERE assistant_id = :assistantId")
    suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity>

    @Query("SELECT * FROM memoryentity")
    fun getAllMemoriesFlow(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memoryentity")
    suspend fun getAllMemories(): List<MemoryEntity>

    @Query("SELECT * FROM memoryentity WHERE id = :id AND assistant_id = :scopeId")
    suspend fun getMemoryByIdInScope(id: Int, scopeId: String): MemoryEntity?

    @Insert
    suspend fun insertMemory(memory: MemoryEntity): Long

    @Update
    suspend fun updateMemory(memory: MemoryEntity)

    @Query("DELETE FROM memoryentity WHERE id = :id AND assistant_id = :scopeId")
    suspend fun deleteMemoryInScope(id: Int, scopeId: String): Int

    @Query("DELETE FROM memoryentity WHERE assistant_id = :assistantId")
    suspend fun deleteMemoriesOfAssistant(assistantId: String)
}
