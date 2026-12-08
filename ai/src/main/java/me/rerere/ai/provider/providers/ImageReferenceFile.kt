package me.rerere.ai.provider.providers

import java.io.File
import java.io.IOException
import java.util.Base64

internal fun referenceImageFile(path: String): File = File(path).also { image ->
    require(image.isAbsolute && image.isFile) { "参考图无法读取，请重新选择图片。" }
}

internal fun File.referenceImageMimeType(): String = when (extension.lowercase()) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    else -> throw IllegalArgumentException("参考图格式不受支持，请使用 PNG、JPEG 或 WebP。")
}

internal fun File.readReferenceImageBase64(): String = try {
    Base64.getEncoder().encodeToString(readBytes())
} catch (_: IOException) {
    throw IOException("参考图无法读取，请重新选择图片。")
}
