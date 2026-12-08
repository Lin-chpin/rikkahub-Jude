package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.repository.AssistantAlbumBusyException
import me.rerere.rikkahub.data.repository.AssistantAlbumImage
import me.rerere.rikkahub.data.repository.AssistantAlbumRepository
import me.rerere.rikkahub.service.ChatService
import kotlin.uuid.Uuid

internal class AssistantAlbumVM(
    id: String,
    repository: AssistantAlbumRepository,
    private val chatService: ChatService,
) : ViewModel() {
    val images: StateFlow<List<AssistantAlbumImage>?> = repository.observeImages(Uuid.parse(id))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _deleting = MutableStateFlow(false)
    val deleting = _deleting.asStateFlow()
    private val _deleteError = MutableStateFlow<Int?>(null)
    val deleteError = _deleteError.asStateFlow()

    fun clearDeleteError() {
        _deleteError.value = null
    }

    fun delete(image: AssistantAlbumImage) {
        if (!_deleting.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                if (!chatService.deleteAssistantAlbumImage(image)) {
                    _deleteError.value = R.string.assistant_album_delete_failed
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: AssistantAlbumBusyException) {
                _deleteError.value = R.string.assistant_album_delete_busy
            } catch (_: Exception) {
                _deleteError.value = R.string.assistant_album_delete_failed
            } finally {
                _deleting.value = false
            }
        }
    }
}
