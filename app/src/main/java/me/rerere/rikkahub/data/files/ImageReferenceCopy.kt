package me.rerere.rikkahub.data.files

import java.io.File

internal fun imageReferenceCopyExtension(mimeType: String?, localPath: String?): String? =
    when (mimeType?.lowercase()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        null, "" -> when (localPath?.let(::File)?.extension?.lowercase()) {
            "jpg", "jpeg" -> "jpg"
            "png" -> "png"
            "webp" -> "webp"
            else -> null
        }
        else -> null
    }

internal fun writeImageReferenceCopy(directory: File, extension: String?, write: (File) -> Unit): File {
    check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
    // Every consumer owns a new file, even when two slots select the same album image.
    val target = File.createTempFile("reference-", ".${extension ?: "jpg"}", directory)
    try {
        write(target)
        return target
    } catch (failure: Throwable) {
        target.delete()
        throw failure
    }
}
