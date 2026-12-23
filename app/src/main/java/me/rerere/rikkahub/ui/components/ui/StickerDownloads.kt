package me.rerere.rikkahub.ui.components.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException

/** 只合并在途请求，磁盘命中由调用方检查。 */
internal class StickerDownloads(private val perHostConcurrency: Int = 6) {
    private inner class Host {
        val permits = Semaphore(perHostConcurrency)
        val active = mutableMapOf<String, CompletableDeferred<Unit>>()
    }

    private val hosts = mutableMapOf<String, Host>()

    suspend fun awaitCurrent(url: String) {
        val host = url.toHttpUrl().host
        val pending = synchronized(hosts) { hosts[host]?.active?.get(url) }
        try {
            pending?.await()
        } catch (cancelled: CancellationException) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
        } catch (_: Exception) {
            // Failed downloads also release the URL for cleanup.
        }
    }

    suspend fun fetch(url: String, cached: () -> Boolean, transfer: suspend () -> Unit) {
        val name = url.toHttpUrl().host
        while (!cached()) {
            val mine = CompletableDeferred<Unit>()
            val (host, existing) = synchronized(hosts) {
                val host = hosts.getOrPut(name) { Host() }
                host to host.active.putIfAbsent(url, mine)
            }
            if (existing != null) {
                try {
                    existing.await()
                    return
                } catch (cancelled: CancellationException) {
                    // 缩略图离屏不应同时取消正在等待同一图片的聊天消息。
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    kotlinx.coroutines.yield()
                    continue
                }
            }
            try {
                try {
                    host.permits.withPermit { if (!cached()) transfer() }
                } catch (error: IOException) {
                    if (error is PermanentStickerDownloadException) throw error
                    delay(500)
                    host.permits.withPermit { if (!cached()) transfer() }
                }
                mine.complete(Unit)
                return
            } catch (error: Throwable) {
                mine.completeExceptionally(error)
                throw error
            } finally {
                synchronized(hosts) {
                    host.active.remove(url)
                    if (host.active.isEmpty()) hosts.remove(name)
                }
            }
        }
    }
}
