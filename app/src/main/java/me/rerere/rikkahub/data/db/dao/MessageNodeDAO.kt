package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity

@Dao
interface MessageNodeDAO {
    @Query("SELECT * FROM message_node WHERE conversation_id = :conversationId ORDER BY node_index ASC")
    suspend fun getNodesOfConversation(conversationId: String): List<MessageNodeEntity>

    @Query("SELECT COUNT(*) FROM message_node WHERE conversation_id = :conversationId")
    suspend fun countOfConversation(conversationId: String): Int

    // Keep the ownership check, but let SQLite seek the ID primary key even before ANALYZE.
    // Otherwise each batch can walk every node in this conversation.
    @Query("SELECT * FROM message_node WHERE +conversation_id = :conversationId AND id IN (:nodeIds)")
    suspend fun getNodesByIds(conversationId: String, nodeIds: List<String>): List<MessageNodeEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM message_node WHERE conversation_id = :conversationId AND id = :nodeId)")
    suspend fun existsInConversation(conversationId: String, nodeId: String): Boolean

    @Query("SELECT * FROM message_node WHERE instr(messages, 'sentinel-') > 0 AND instr(messages, 'images') > 0")
    suspend fun getLegacySentinelImageCandidates(): List<MessageNodeEntity>

    @Query(
        """
        SELECT n.id AS nodeId, c.id AS conversationId, c.assistant_id AS assistantId,
               c.title AS conversationTitle, n.messages
        FROM conversationentity c JOIN message_node n ON n.conversation_id = c.id
        WHERE c.assistant_id = :assistantId AND instr(n.messages, '"image"') > 0
        """
    )
    fun observeAssistantAlbumMessages(assistantId: String): Flow<List<AssistantAlbumMessageRow>>

    @Query(
        """
        SELECT n.id AS nodeId, c.id AS conversationId, c.assistant_id AS assistantId,
               c.title AS conversationTitle, n.messages
        FROM conversationentity c JOIN message_node n ON n.conversation_id = c.id
        WHERE instr(n.messages, '"image"') > 0
        """
    )
    fun observeAllAssistantAlbumMessages(): Flow<List<AssistantAlbumMessageRow>>

    @Query("""SELECT messages FROM message_node WHERE instr(messages, '"image"') > 0""")
    fun observeAlbumMessageCandidates(): Flow<List<String>>

    @Query(
        """
        SELECT EXISTS (
            SELECT 1 FROM message_node WHERE instr(messages, :encodedName) > 0 OR instr(messages, :name) > 0
            UNION ALL SELECT 1 FROM favorites WHERE instr(snapshot_json, :encodedName) > 0 OR instr(snapshot_json, :name) > 0
            UNION ALL SELECT 1 FROM recycle_bin WHERE instr(snapshot_json, :encodedName) > 0 OR instr(snapshot_json, :name) > 0
            UNION ALL SELECT 1 FROM moments WHERE instr(images, :encodedName) > 0 OR instr(images, :name) > 0
            UNION ALL SELECT 1 FROM GenMediaEntity
                WHERE instr(path, :encodedName) > 0 OR instr(path, :name) > 0
                   OR instr(source_paths, :encodedName) > 0 OR instr(source_paths, :name) > 0
        )
        """
    )
    suspend fun hasAttachmentReference(encodedName: String, name: String): Boolean

    @Query(
        "SELECT id, node_index AS nodeIndex, mcp_reply_task_id AS replyTaskId FROM message_node " +
            "WHERE conversation_id = :conversationId ORDER BY node_index ASC"
    )
    suspend fun getNodeMetaOfConversation(conversationId: String): List<MessageNodeMetaRow>

    @Query("SELECT * FROM message_node INDEXED BY index_message_node_conversation_id_mcp_task_id WHERE conversation_id = :conversationId AND mcp_task_id = :taskId ORDER BY node_index LIMIT 1")
    suspend fun taskNode(conversationId: String, taskId: String): MessageNodeEntity?

    @Query("SELECT * FROM message_node WHERE conversation_id = :conversationId ORDER BY node_index DESC LIMIT :limit OFFSET :offset")
    suspend fun latestNodes(conversationId: String, limit: Int, offset: Int): List<MessageNodeEntity>

    @Query(
        "SELECT * FROM message_node WHERE conversation_id = :conversationId " +
            "ORDER BY node_index ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageNodeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(nodes: List<MessageNodeEntity>)

    @Insert
    suspend fun insertNewAll(nodes: List<MessageNodeEntity>)

    @Update
    suspend fun updateAll(nodes: List<MessageNodeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(node: MessageNodeEntity)

    @Update
    suspend fun update(node: MessageNodeEntity)

    @Query("DELETE FROM message_node WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)

    @Query("DELETE FROM message_node WHERE id = :nodeId")
    suspend fun deleteById(nodeId: String)

    @Query("DELETE FROM message_node WHERE id IN (:nodeIds)")
    suspend fun deleteByIds(nodeIds: List<String>)

    // 使用 @RawQuery 绕过 Room 编译期校验，以便使用 json_each() 虚拟表
    @RawQuery
    suspend fun getTokenStatsRaw(query: SupportSQLiteQuery): MessageTokenStats

    @RawQuery
    suspend fun getMessageCountPerDayRaw(query: SupportSQLiteQuery): List<MessageDayCount>
}

data class MessageNodeMetaRow(
    val id: String,
    val nodeIndex: Int,
    val replyTaskId: String? = null,
)

data class AssistantAlbumMessageRow(
    val nodeId: String,
    val conversationId: String,
    val assistantId: String,
    val conversationTitle: String,
    val messages: String,
)

data class MessageTokenStats(
    val totalMessages: Int = 0,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
)

data class MessageDayCount(val day: String, val count: Int)

// SQLite json_each() 展开 messages JSON 数组，json_extract() 提取 Token 字段并聚合
private val TOKEN_STATS_SQL = SimpleSQLiteQuery(
    "SELECT COUNT(*) AS totalMessages, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.promptTokens') AS INTEGER)), 0) AS promptTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.completionTokens') AS INTEGER)), 0) AS completionTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cachedTokens') AS INTEGER)), 0) AS cachedTokens " +
        "FROM message_node mn, json_each(mn.messages) j"
)

suspend fun MessageNodeDAO.getTokenStats(): MessageTokenStats = getTokenStatsRaw(TOKEN_STATS_SQL)

// 按用户消息的 createdAt 字段（LocalDateTime ISO 字符串前10位即日期）统计每日消息数
suspend fun MessageNodeDAO.getMessageCountPerDay(startDate: String): List<MessageDayCount> =
    getMessageCountPerDayRaw(
        SimpleSQLiteQuery(
            "SELECT substr(json_extract(j.value, '$.createdAt'), 1, 10) AS day, " +
                "COUNT(*) AS count " +
                "FROM message_node mn, json_each(mn.messages) j " +
                "WHERE json_extract(j.value, '$.role') = 'user' " +
                "AND json_extract(j.value, '$.createdAt') >= ? " +
                "GROUP BY day",
            arrayOf(startDate)
        )
    )

