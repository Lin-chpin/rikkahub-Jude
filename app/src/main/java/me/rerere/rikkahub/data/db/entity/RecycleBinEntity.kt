package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.utils.JsonInstant

@Entity(
    tableName = "recycle_bin",
    indices = [Index("conversation_id"), Index("assistant_id")],
)
data class RecycleBinEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val title: String,
    @ColumnInfo(name = "deleted_at") val deletedAt: Long,
    @ColumnInfo(name = "conversation_id") val conversationId: String?,
    @ColumnInfo(name = "assistant_id") val assistantId: String?,
    @ColumnInfo(name = "snapshot_json") val snapshotJson: String,
) {
    internal fun summary() = RecycleBinEntry(id, kind, title, deletedAt, conversationId, assistantId)
}

data class RecycleBinEntry(
    val id: String,
    val kind: String,
    val title: String,
    val deletedAt: Long,
    val conversationId: String?,
    val assistantId: String?,
)

object RecycleBinKind {
    const val CONVERSATION = "conversation"
    const val FAVORITE = "favorite"
}

@Serializable
internal data class TrashedConversation(
    val conversation: Conversation,
    val favorites: List<FavoriteEntity>,
)

internal fun RecycleBinEntity.favoriteSnapshots(): List<FavoriteEntity> = when (kind) {
    RecycleBinKind.CONVERSATION -> JsonInstant.decodeFromJsonElement(
        JsonInstant.parseToJsonElement(snapshotJson).jsonObject.getValue("favorites"),
    )
    RecycleBinKind.FAVORITE -> listOf(JsonInstant.decodeFromString<FavoriteEntity>(snapshotJson))
    else -> throw SerializationException("Unknown recycle bin entry kind")
}
