package me.rerere.rikkahub.ui.components.ui

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.AssistantAlbumImage
import me.rerere.rikkahub.data.repository.AssistantAlbumRepository

internal class LocalAlbumPickerState(
    repository: AssistantAlbumRepository,
    private val filesManager: FilesManager,
    val maxSelection: Int,
) {
    val groups = repository.observeAllAlbumGroups()
    private val selection = LocalAlbumSelection(maxSelection)
    val selected: List<AssistantAlbumImage> get() = selection.selected
    var resolving by mutableStateOf(false)
        private set
    var unavailable by mutableStateOf(false)
        private set

    fun toggle(image: AssistantAlbumImage) = selection.toggle(image)

    suspend fun resolveImage(image: AssistantAlbumImage): Uri? = withContext(Dispatchers.IO) {
        filesManager.resolveLocalAlbumImageUri(image.imageUrl)
    }

    suspend fun resolveSelection(images: List<AssistantAlbumImage>): List<Uri>? {
        if (resolving || images.isEmpty() || images.size > maxSelection) return null
        resolving = true
        unavailable = false
        return try {
            val resolved = withContext(Dispatchers.IO) {
                resolveLocalAlbumSelection(images, maxSelection) { filesManager.resolveLocalAlbumImageUri(it) }
            }
            if (resolved == null) {
                unavailable = true
                null
            } else {
                resolved
            }
        } finally {
            resolving = false
        }
    }
}
