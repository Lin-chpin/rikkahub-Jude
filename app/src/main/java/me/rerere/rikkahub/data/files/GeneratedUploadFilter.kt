package me.rerere.rikkahub.data.files

import me.rerere.rikkahub.data.db.entity.ManagedFileEntity

internal fun excludedGeneratedUploadPaths(
    uploads: List<ManagedFileEntity>,
    albumRelativePaths: Set<String>,
): Set<String> = albumRelativePaths.filterTo(mutableSetOf()) { it.startsWith("upload/") }.apply {
    uploads.filter { file ->
        file.folder == FileFolders.UPLOAD &&
            file.displayName.startsWith("generated_image.", ignoreCase = true)
    }.mapTo(this, ManagedFileEntity::relativePath)
}
