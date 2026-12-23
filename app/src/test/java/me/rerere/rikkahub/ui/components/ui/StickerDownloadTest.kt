package me.rerere.rikkahub.ui.components.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertFalse
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StickerDownloadTest {
    @Test fun cacheHitSkipsNetworkAndConcurrentConsumersShareOneRequest() = runBlocking {
        val downloads = StickerDownloads()
        val url = "https://images.test/a"
        val ready = CompletableDeferred<Unit>()
        var requests = 0
        val jobs = List(3) {
            launch { downloads.fetch(url, { false }) { requests++; ready.await() } }
        }
        yield()
        ready.complete(Unit)
        jobs.forEach { it.join() }
        downloads.fetch(url, { true }) { error("network on cache hit") }
        assertEquals(1, requests)
    }

    @Test fun oneHostCannotBlockOtherHosts() = runBlocking {
        val downloads = StickerDownloads()
        val ready = CompletableDeferred<Unit>()
        var count = 0
        val jobs = List(8) { i ->
            launch { downloads.fetch("https://a.test/$i", { false }) { count++; ready.await() } }
        }
        yield()
        assertEquals(6, count)
        var otherLoaded = false
        downloads.fetch("https://b.test/1", { false }) { otherLoaded = true }
        assertTrue(otherLoaded)
        ready.complete(Unit)
        jobs.forEach { it.join() }
        assertEquals(8, count)
    }

    @Test fun failedDownloadRetriesOnceAndDoesNotPreventManualRetry() = runBlocking {
        val downloads = StickerDownloads()
        var calls = 0
        val url = "https://images.test/retry"
        val result = runCatching {
            downloads.fetch(url, { false }) { calls++; throw IOException("timeout") }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(2, calls)
        downloads.fetch(url, { false }) { calls++ }
        assertEquals(3, calls)
    }

    @Test fun removingThumbnailDoesNotCancelWaitingPreview() = runBlocking {
        val downloads = StickerDownloads()
        val url = "https://images.test/shared"
        val ready = CompletableDeferred<Unit>()
        val first = launch { downloads.fetch(url, { false }) { ready.await() } }
        var complete = false
        val second = launch { downloads.fetch(url, { false }) { complete = true } }
        yield()
        first.cancel()
        second.join()
        assertTrue(complete)
    }

    @Test fun cancellingDuringBodyReadCancelsCallAndLeavesNoCacheFile() = runBlocking {
        val dir = Files.createTempDirectory("sticker-download").toFile()
        val target = dir.resolve("image.bin")
        val reading = CompletableDeferred<Call>()
        val closed = CompletableDeferred<Unit>()
        val releaseRead = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    reading.complete(chain.call())
                    if (!releaseRead.await(5, TimeUnit.SECONDS)) throw IOException("Read not released")
                    throw IOException("Fixture read interrupted")
                }
                override fun timeout(): Timeout = Timeout.NONE
                override fun close() { closed.complete(Unit) }
            }.buffer().asResponseBody(contentLength = 1)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build()
        }.build()

        try {
            val download = launch { downloadSticker("https://images.test/blocked", target, client) }
            val call = withTimeout(5_000) { reading.await() }
            download.cancel()
            assertTrue(call.isCanceled())
            releaseRead.countDown()
            download.cancelAndJoin()
            withTimeout(5_000) { closed.await() }
            assertFalse(target.exists())
        } finally {
            releaseRead.countDown()
            client.dispatcher.executorService.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test fun permanentHttpFailureDoesNotRetry() = runBlocking {
        var calls = 0
        val result = runCatching {
            StickerDownloads().fetch("https://images.test/forbidden", { false }) {
                calls++
                throw PermanentStickerDownloadException("Sticker HTTP 403")
            }
        }
        assertTrue(result.exceptionOrNull() is PermanentStickerDownloadException)
        assertEquals(1, calls)
    }

    @Test fun firstLookupMigratesLegacyFileAndRemovalClearsBothLocations() {
        val root = Files.createTempDirectory("sticker-cache").toFile()
        try {
            val files = root.resolve("files")
            val cache = root.resolve("cache")
            val disk = StickerDiskCache(files, cache)
            val url = "https://images.test/old"
            val target = disk.target(url)
            val legacy = cache.resolve("sticker_cache_v1").resolve(target.name)
            legacy.parentFile!!.mkdirs()
            legacy.writeText("image")
            assertEquals(target, disk.find(url))
            assertEquals("image", target.readText())
            assertFalse(legacy.exists())
            legacy.writeText("stale")
            disk.delete(url)
            assertFalse(target.exists())
            assertFalse(legacy.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
