package me.rerere.rikkahub.data.files

import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class GeneratedUploadFilterTest {
    @Test
    fun hidesLegacyGeneratedUploadsByNameAndAlbumMembership() {
        val uploads = listOf(
            file("upload/legacy.png", "generated_image.png"),
            file("upload/assistant-image.png", "image.png"),
            file("upload/user.png", "camera.png"),
            file("images/new.png", "generated_image.png", FileFolders.IMAGES),
        )
        val hidden = excludedGeneratedUploadPaths(
            uploads,
            setOf("upload/assistant-image.png", "upload/untracked.png", "images/new.png"),
        )

        assertEquals(setOf("upload/legacy.png", "upload/assistant-image.png", "upload/untracked.png"), hidden)
        assertEquals(listOf("upload/user.png"), uploads.filter {
            it.folder == FileFolders.UPLOAD && it.relativePath !in hidden
        }.map(ManagedFileEntity::relativePath))
    }

    private fun file(path: String, name: String, folder: String = FileFolders.UPLOAD) =
        ManagedFileEntity(
            relativePath = path,
            displayName = name,
            folder = folder,
            mimeType = "image/png",
            sizeBytes = 30,
            createdAt = 1,
            updatedAt = 1,
        )
}
