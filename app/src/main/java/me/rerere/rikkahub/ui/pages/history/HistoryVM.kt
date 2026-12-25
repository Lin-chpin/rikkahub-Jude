package me.rerere.rikkahub.ui.pages.history

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.entity.RecycleBinEntry
import me.rerere.rikkahub.data.db.entity.RecycleBinKind
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.service.StorageCleanupService
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import kotlin.uuid.Uuid

private const val TAG = "HistoryVM"

class HistoryVM(
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val chatService: ChatService,
    private val favoriteRepository: FavoriteRepository,
    private val storageCleanup: StorageCleanupService,
) : ViewModel() {
    val assistant = settingsStore.settingsFlow
        .map { it.getCurrentAssistant() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val conversations = assistant.flatMapLatest { assistant ->
        conversationRepo.getConversationsOfAssistant(assistant?.id ?: Uuid.random())
    }.catch {
        Log.e(TAG, "Error: ${it.message}")
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    internal val trashEntries = conversationRepo.recycleBinEntries()

    internal suspend fun countFavorites(conversations: List<Conversation>): Int =
        conversations.sumOf { conversationRepo.countConversationFavorites(it.id) }

    internal suspend fun trashConversation(conversation: Conversation, fallbackTitle: String): RecycleBinEntry? =
        chatService.trashConversation(conversation, fallbackTitle)

    internal suspend fun restore(entry: RecycleBinEntry): Boolean = when (entry.kind) {
        RecycleBinKind.CONVERSATION -> chatService.restoreTrashedConversation(entry.id)
        RecycleBinKind.FAVORITE -> chatService.applyRestoredFavorite(favoriteRepository.restoreTrashed(entry.id))
        else -> false
    }

    internal suspend fun discard(entry: RecycleBinEntry): Boolean =
        storageCleanup.discardRecycleBinEntry(entry.id)

    fun togglePinStatus(conversationId: Uuid) {
        viewModelScope.launch {
            chatService.mutateConversation(conversationId) { it.copy(isPinned = !it.isPinned) }
        }
    }

    fun getPinnedConversations(): Flow<List<Conversation>> =
        conversationRepo.getPinnedConversations()
}
