package me.rerere.rikkahub.ui.pages.favorite

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import me.rerere.rikkahub.data.favorite.NodeFavoriteAdapter
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.service.ChatService
import kotlin.uuid.Uuid

data class NodeFavoriteListItem(
    val id: String,
    val refKey: String,
    val conversationId: Uuid,
    val nodeId: Uuid,
    val conversationTitle: String,
    val preview: String,
    val createdAt: Long,
)

class FavoriteVM(
    private val favoriteRepository: FavoriteRepository,
    private val chatService: ChatService,
) : ViewModel() {
    val nodeFavorites = favoriteRepository
        .listNodeFavoritesWithLiveConversation()
        .map { favorites ->
            favorites.mapNotNull { entity ->
                val ref = NodeFavoriteAdapter.decodeRef(entity) ?: return@mapNotNull null
                if (entity.refKey != NodeFavoriteAdapter.buildRefKey(ref.conversationId.toString(), ref.nodeId.toString())) {
                    return@mapNotNull null
                }
                val meta = NodeFavoriteAdapter.decodeMeta(entity)

                NodeFavoriteListItem(
                    id = entity.id,
                    refKey = entity.refKey,
                    conversationId = ref.conversationId,
                    nodeId = ref.nodeId,
                    conversationTitle = meta?.title.orEmpty(),
                    preview = meta?.previewText ?: "",
                    createdAt = entity.createdAt,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    internal suspend fun trashFavorite(item: NodeFavoriteListItem) =
        favoriteRepository.trash(item.refKey)?.also {
            chatService.updateFavoriteMarker(item.conversationId, item.nodeId, favorited = false)
        }

    internal suspend fun hasLiveSource(item: NodeFavoriteListItem): Boolean =
        favoriteRepository.hasLiveNodeFavoriteSource(item.conversationId, item.nodeId)

    internal suspend fun restoreFavorite(id: String): Boolean = chatService.applyRestoredFavorite(favoriteRepository.restoreTrashed(id))
}
