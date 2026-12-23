package me.rerere.rikkahub.ui.components.ui

import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val CACHE_NAME = "sticker_cache_v1"
private val stickerDownloads = StickerDownloads()

internal class PermanentStickerDownloadException(message: String) : IOException(message)

internal fun stickerHttpClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .callTimeout(45, TimeUnit.SECONDS)
    .build()

internal class StickerDiskCache(filesDir: File, cacheDir: File) {
    private val directory = filesDir.resolve(CACHE_NAME)
    private val legacyDirectory = cacheDir.resolve(CACHE_NAME)

    fun target(url: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return directory.resolve(digest.joinToString("") { "%02x".format(it) } + ".bin")
    }

    fun find(url: String): File? {
        val current = target(url)
        if (current.ready()) return current
        val legacy = legacyDirectory.resolve(current.name)
        if (!legacy.ready()) return current.takeIf(File::ready)
        // Rename makes an existing legacy image available to Coil without a first-frame copy.
        directory.mkdirs()
        legacy.renameTo(current)
        return current.takeIf(File::ready)
    }

    fun migrate(url: String): File? {
        find(url)?.let { return it }
        val current = target(url)
        val legacy = legacyDirectory.resolve(current.name)
        if (!legacy.ready()) return current.takeIf(File::ready)
        val temp = File.createTempFile("sticker_", ".tmp", directory)
        try {
            legacy.copyTo(temp, overwrite = true)
            if (temp.ready() && temp.renameTo(current)) legacy.delete()
            return current.takeIf(File::ready)
        } catch (error: IOException) {
            return current.takeIf(File::ready) ?: throw error
        } finally {
            temp.delete()
        }
    }

    fun delete(url: String) {
        val current = target(url)
        current.delete()
        legacyDirectory.resolve(current.name).delete()
    }
}

private fun File.ready() = isFile && length() > 0L

internal suspend fun awaitStickerDownload(url: String) = stickerDownloads.awaitCurrent(url)

internal suspend fun loadSticker(
    disk: StickerDiskCache,
    url: String,
    client: OkHttpClient,
    force: Boolean = false,
): File {
    val target = disk.target(url)
    if (force) disk.delete(url) else disk.find(url)?.let { return it }
    stickerDownloads.fetch(url, { target.ready() }) {
        if (!force && disk.migrate(url) != null) return@fetch
        downloadSticker(url, target, client)
    }
    if (!target.ready()) throw IOException("Sticker cache missing after download")
    return target
}
