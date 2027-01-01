package me.rerere.ai.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

private const val MAX_DECODE_EDGE = 2_048
private const val MAX_JPEG_BYTES = 100_000
private const val COMPACT_MAX_JPEG_BYTES = 32_000

fun encodeHistoricalImageThumbnail(file: File, compact: Boolean = false): String? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    val edge = maxOf(options.outWidth, options.outHeight)
    if (edge <= 0) return null
    options.inSampleSize = 1
    val decodeEdge = if (compact) 768 else MAX_DECODE_EDGE
    while (edge / options.inSampleSize > decodeEdge) options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    val decoded = BitmapFactory.decodeFile(file.path, options) ?: return null
    try {
        val oriented = file.normalizeByExif(decoded)
        try {
            return encodeThumbnailJpeg(oriented, compact)
        } finally {
            if (oriented !== decoded) oriented.recycle()
        }
    } finally {
        decoded.recycle()
    }
}

private fun encodeThumbnailJpeg(bitmap: Bitmap, compact: Boolean): String? {
    val output = ByteArrayOutputStream()
    val maxBytes = if (compact) COMPACT_MAX_JPEG_BYTES else MAX_JPEG_BYTES
    val edges = if (compact) listOf(384, 288, 192) else listOf(1_024, 768, 512)
    val seenEdges = mutableSetOf<Int>()
    val sourceEdge = maxOf(bitmap.width, bitmap.height)
    for (maxEdge in edges) {
        val targetEdge = minOf(sourceEdge, maxEdge)
        if (!seenEdges.add(targetEdge)) continue
        val scale = targetEdge.toDouble() / sourceEdge
        val scaled = if (scale == 1.0) bitmap else Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).roundToInt().coerceAtLeast(1),
            (bitmap.height * scale).roundToInt().coerceAtLeast(1),
            true,
        )
        try {
            for (quality in listOf(82, 70, 58)) {
                output.reset()
                if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, output) && output.size() in 1..maxBytes) {
                    return Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
                }
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }
    return null
}
