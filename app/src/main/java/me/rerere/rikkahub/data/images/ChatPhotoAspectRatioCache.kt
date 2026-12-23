package me.rerere.rikkahub.data.images

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.util.LinkedHashMap

/**
 * Keeps image bounds available across chat list disposal so re-entering the viewport
 * does not need to wait for Coil to decode the image before measuring its card.
 */
internal object ChatPhotoAspectRatioCache {
    private const val MAX_ENTRIES = 192

    private val lock = Any()
    private val ratios = object : LinkedHashMap<String, Float>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Float>?): Boolean =
            size > MAX_ENTRIES
    }

    fun cached(url: String): Float? = synchronized(lock) { ratios[url] }

    fun getOrRead(context: Context, url: String): Float? {
        cached(url)?.let { return it }

        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        return try {
            val uri = Uri.parse(url)
            when (uri.scheme?.lowercase()) {
                "file" -> uri.path?.let { BitmapFactory.decodeFile(it, options) }
                "content" -> context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, options)
                }
                null -> BitmapFactory.decodeFile(File(url).absolutePath, options)
                else -> return null
            }
            val orientation = readOrientation {
                if (uri.scheme == null) File(url).inputStream() else context.contentResolver.openInputStream(uri)
            }
            val (width, height) = orientedSize(options.outWidth, options.outHeight, orientation)
            record(url, width, height)
        } catch (_: Exception) {
            null
        }
    }

    fun record(url: String, width: Int, height: Int): Float? {
        val ratio = chatPhotoAspectRatio(width, height) ?: return null
        synchronized(lock) { ratios[url] = ratio }
        return ratio
    }
}

private const val MIN_CHAT_PHOTO_ASPECT_RATIO = 0.2f
private const val MAX_CHAT_PHOTO_ASPECT_RATIO = 5f

internal fun chatPhotoAspectRatio(width: Int, height: Int): Float? {
    if (width <= 0 || height <= 0) return null
    val ratio = width.toFloat() / height.toFloat()
    if (!ratio.isFinite() || ratio <= 0f) return null
    return ratio.coerceIn(MIN_CHAT_PHOTO_ASPECT_RATIO, MAX_CHAT_PHOTO_ASPECT_RATIO)
}

internal fun chatPhotoStackAspectRatio(aspectRatio: Float): Float {
    if (!aspectRatio.isFinite() || aspectRatio <= 0f) return DEFAULT_CHAT_STACK_ASPECT_RATIO
    return aspectRatio.coerceIn(0.75f, 1.2f)
}

internal fun shouldCacheChatPhotoMimeType(mimeType: String): Boolean =
    mimeType.startsWith("image/", ignoreCase = true)

internal const val DEFAULT_CHAT_STACK_ASPECT_RATIO = 0.9f
