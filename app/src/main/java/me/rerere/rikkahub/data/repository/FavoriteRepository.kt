package me.rerere.rikkahub.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.favorite.NodeFavoriteAdapter
import me.rerere.rikkahub.data.model.FavoriteType
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.data.db.entity.RecycleBinEntity
import me.rerere.rikkahub.data.db.entity.RecycleBinEntry
import me.rerere.rikkahub.data.db.entity.RecycleBinKind
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

class FavoriteRepository(
    private val database: AppDatabase,
) {
    private val dao = database.favoriteDao()

    internal suspend fun trash(refKey: String): RecycleBinEntry? = database.withTransaction {
        val favorite = dao.getByRefKey(refKey) ?: return@withTransaction null
        val source = NodeFavoriteAdapter.decodeRef(favorite)?.let { ref ->
            database.conversationDao().getConversationById(ref.conversationId.toString())
        }
        val meta = NodeFavoriteAdapter.decodeMeta(favorite)
        val row = RecycleBinEntity(
            id = Uuid.random().toString(),
            kind = RecycleBinKind.FAVORITE,
            title = meta?.previewText?.takeIf(String::isNotBlank) ?: meta?.title.orEmpty(),
            deletedAt = System.currentTimeMillis(),
            conversationId = source?.id,
            assistantId = source?.assistantId,
            snapshotJson = JsonInstant.encodeToString(favorite),
        )
        database.recycleBinDao().insert(row)
        dao.deleteById(favorite.id)
        row.summary()
    }

    internal suspend fun restoreTrashed(id: String): FavoriteEntity? = database.withTransaction {
        val trash = database.recycleBinDao()
        val row = trash.getById(id)?.takeIf { it.kind == RecycleBinKind.FAVORITE } ?: return@withTransaction null
        val favorite = JsonInstant.decodeFromString<FavoriteEntity>(row.snapshotJson)
        if (favorite.type == FavoriteType.NODE.value) {
            val ref = NodeFavoriteAdapter.decodeRef(favorite) ?: return@withTransaction null
            val conversationId = ref.conversationId.toString()
            if (!database.conversationDao().existsById(conversationId) ||
                !database.messageNodeDao().existsInConversation(conversationId, ref.nodeId.toString())
            ) return@withTransaction null
        } else if (row.conversationId?.let { !database.conversationDao().existsById(it) } == true) {
            return@withTransaction null
        }
        dao.restoreMissing(listOf(favorite))
        val current = dao.getByRefKey(favorite.refKey) ?: return@withTransaction null
        trash.deleteById(id)
        current
    }

    fun listAll(): Flow<List<FavoriteEntity>> = dao.listAll()

    fun listByType(type: FavoriteType): Flow<List<FavoriteEntity>> = dao.listByType(type.value)

    internal fun listNodeFavoritesWithLiveConversation(): Flow<List<FavoriteEntity>> =
        dao.listNodeFavoritesWithLiveConversation(FavoriteType.NODE.value)

    internal suspend fun hasLiveNodeFavoriteSource(conversationId: Uuid, nodeId: Uuid): Boolean =
        dao.hasLiveNodeFavoriteSource(FavoriteType.NODE.value, conversationId.toString(), nodeId.toString())

    suspend fun getByRefKey(refKey: String): FavoriteEntity? = dao.getByRefKey(refKey)

    suspend fun existsByRefKey(refKey: String): Boolean = dao.existsByRefKey(refKey)

    suspend fun deleteByRefKey(refKey: String): Int = dao.deleteByRefKey(refKey)

    suspend fun deleteById(id: String): Int = dao.deleteById(id)

    suspend fun upsert(entity: FavoriteEntity) = dao.upsert(entity)

    suspend fun addNodeFavorite(target: NodeFavoriteTarget): FavoriteEntity? = database.withTransaction {
        if (!database.conversationDao().existsById(target.conversationId.toString())) return@withTransaction null
        val refKey = NodeFavoriteAdapter.buildRefKey(target)
        val existing = dao.getByRefKey(refKey)
        val favorite = NodeFavoriteAdapter.buildFavoriteEntity(
            target = target,
            existing = existing,
        )
        dao.upsert(favorite)
        favorite
    }

    suspend fun removeNodeFavorite(conversationId: Uuid, nodeId: Uuid): Int {
        return if (trash(NodeFavoriteAdapter.buildRefKey(conversationId.toString(), nodeId.toString())) != null) 1 else 0
    }

    suspend fun isNodeFavorited(conversationId: Uuid, nodeId: Uuid): Boolean {
        return dao.existsByRefKey(NodeFavoriteAdapter.buildRefKey(conversationId.toString(), nodeId.toString()))
    }
}
