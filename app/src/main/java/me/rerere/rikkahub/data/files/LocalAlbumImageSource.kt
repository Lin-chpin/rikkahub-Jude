package me.rerere.rikkahub.data.files

import java.io.File
import java.net.URI

internal sealed interface LocalAlbumImageSource {
    data class LocalFile(val file: File) : LocalAlbumImageSource
    data class Content(val uri: String) : LocalAlbumImageSource
}

internal fun resolveLocalAlbumImageSource(imageUrl: String): LocalAlbumImageSource? {
    if (imageUrl.isBlank()) return null
    return try {
        val localPath = File(imageUrl)
        if (localPath.isAbsolute) {
            return localPath.takeIf { it.isFile && it.canRead() }?.let(LocalAlbumImageSource::LocalFile)
        }
        val uri = URI(imageUrl)
        when (uri.scheme?.lowercase()) {
            "file" -> {
                if (!uri.rawAuthority.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) return null
                File(uri).takeIf { it.isFile && it.canRead() }?.let(LocalAlbumImageSource::LocalFile)
            }
            "content" -> if (!uri.authority.isNullOrBlank()) LocalAlbumImageSource.Content(imageUrl) else null
            else -> null
        }
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.net.URISyntaxException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
