package me.rerere.rikkahub.data.images

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.File
import java.io.InputStream

internal fun readOrientation(open: () -> InputStream?): Int = try {
    open()?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) } ?: 1
} catch (_: Exception) {
    1
}

internal fun orientedSize(width: Int, height: Int, orientation: Int) =
    if (orientation in 5..8) height to width else width to height

// EXIF 5 和 7 是沿对角线镜像，旋转后再沿输出图像的横轴方向翻转。
internal fun orientationTransform(orientation: Int): Pair<Int, Boolean> = when (orientation) {
    2 -> 0 to true
    3 -> 180 to false
    4 -> 180 to true
    5 -> 90 to true
    6 -> 90 to false
    7 -> 270 to true
    8 -> 270 to false
    else -> 0 to false
}

// 仅对尚未登记的私有副本操作。无方向标记时保留原文件，包括动图和透明通道。
internal fun normalizePhoto(file: File, forceJpeg: Boolean = false): File {
    val orientation = readOrientation { file.inputStream() }
    if (orientation !in 2..8 && !forceJpeg) return file
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    check(options.outWidth > 0 && options.outHeight > 0)
    val budget = Runtime.getRuntime().maxMemory() / 4
    while ((options.outWidth / options.inSampleSize.coerceAtLeast(1)).toLong() *
        (options.outHeight / options.inSampleSize.coerceAtLeast(1)) * 8 > budget) {
        options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
    }
    options.inJustDecodeBounds = false
    val (angle, mirror) = orientationTransform(orientation)
    val matrix = Matrix().apply {
        setRotate(angle.toFloat())
        if (mirror) postScale(-1f, 1f)
    }
    @Suppress("DEPRECATION")
    val format = when (file.extension.lowercase()) {
        "png" -> Bitmap.CompressFormat.PNG
        "webp" -> Bitmap.CompressFormat.WEBP
        else -> Bitmap.CompressFormat.JPEG
    }
    val target = if (format == Bitmap.CompressFormat.JPEG && file.extension.lowercase() !in setOf("jpg", "jpeg"))
        File(file.parentFile, file.nameWithoutExtension + ".jpg") else file
    val source = checkNotNull(BitmapFactory.decodeFile(file.path, options))
    try {
        val result = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        try {
            target.outputStream().use { check(result.compress(format, 95, it)) }
            if (target != file) check(file.delete())
            return target
        } finally {
            if (result !== source) result.recycle()
        }
    } catch (failure: Throwable) {
        if (target != file) target.delete()
        throw failure
    } finally {
        source.recycle()
    }
}
