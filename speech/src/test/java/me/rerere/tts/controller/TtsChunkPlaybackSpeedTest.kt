package me.rerere.tts.controller

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TtsChunkPlaybackSpeedTest {
    @Test
    fun consumingAudioReleasesOnlyItsOwnPrefetch() = runBlocking {
        val cache = ConcurrentHashMap<UUID, Deferred<Int>>()
        val id = UUID.randomUUID()
        val prior = CompletableDeferred(1)
        val current = CompletableDeferred(2)
        cache[id] = current
        assertEquals(1, cache.consumePrefetched(id, prior))
        assertEquals(current, cache[id])
        assertEquals(2, cache.consumePrefetched(id, current))
        assertNull(cache[id])
    }

    @Test
    fun appendedSpeechKeepsItsOwnSpeedAfterReindexing() {
        val chunker = TextChunker(maxChunkLength = 3)
        val current = chunker.playbackChunks("慢慢来。", false, null, true, 0.92f).single()
        val appended = chunker.playbackChunks("快走。出发。", true, null, false, 1.08f)
            .mapIndexed { i, chunk -> chunk.copy(index = i + 1) }

        assertEquals(listOf(0.92f, 1.08f, 1.08f), (listOf(current) + appended).map { it.playbackSpeed })
        assertNull(chunker.playbackChunks("普通播放", false, null, false, null).single().playbackSpeed)
    }
}
