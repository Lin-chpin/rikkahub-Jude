package me.rerere.rikkahub.ui.components.ui

import androidx.compose.runtime.mutableStateListOf
import me.rerere.rikkahub.data.repository.AssistantAlbumImage

internal class LocalAlbumSelection(private val maxSelection: Int) {
    private val images = mutableStateListOf<AssistantAlbumImage>()
    val selected: List<AssistantAlbumImage> get() = images

    fun toggle(image: AssistantAlbumImage) {
        val index = images.indexOfFirst { it.stableKey == image.stableKey }
        if (index >= 0) images.removeAt(index) else if (images.size < maxSelection) images.add(image)
    }
}

internal suspend fun <T : Any> resolveLocalAlbumSelection(
    images: List<AssistantAlbumImage>,
    maxSelection: Int,
    resolve: suspend (String) -> T?,
): List<T>? {
    if (images.isEmpty() || images.size > maxSelection) return null
    val resolved = ArrayList<T>(images.size)
    // Resolve the entire selection before a consumer starts copying; a missing source never
    // turns a multi-image confirmation into a silent partial import.
    for (image in images) resolved += resolve(image.imageUrl) ?: return null
    return resolved
}
