package me.rerere.tts.controller

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SingleUseTtsStreamTest {
    private val first = AudioChunk(byteArrayOf(1), AudioFormat.MP3)

    @Test
    fun failedLoadPreservesCauseAndNeverResendsFirstChunk() = runBlocking {
        for (sentAudio in listOf(false, true)) {
            val failure = IOException("provider failure")
            var requests = 0
            val playback = flow {
                requests++
                if (sentAudio) emit(first)
                throw failure
            }.singleUsePlayback()
            val received = mutableListOf<AudioChunk>()
            assertSame(failure, runCatching { playback.toList(received) }.exceptionOrNull())
            repeat(3) {
                assertTrue(runCatching { playback.toList(received) }.exceptionOrNull() is IOException)
            }
            assertEquals(1, requests)
            assertEquals(if (sentAudio) listOf(first) else emptyList(), received)
        }
    }

    @Test
    fun concurrentOpenAndCancellationDoNotRestartSynthesis() = runBlocking {
        var requests = 0
        var cancelled = false
        val opened = CompletableDeferred<Unit>()
        val playback = flow {
            requests++
            emit(first)
            opened.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }.singleUsePlayback()

        withTimeout(5_000) {
            val original = launch { playback.collect() }
            opened.await()
            assertTrue(runCatching { playback.collect() }.exceptionOrNull() is IOException)
            original.cancelAndJoin()
            assertTrue(cancelled)
            assertTrue(runCatching { playback.collect() }.exceptionOrNull() is IOException)
        }
        assertEquals(1, requests)
    }

    @Test
    fun intentionalNewPlaybackHasItsOwnCollection() = runBlocking {
        var requests = 0
        val source = flow {
            requests++
            emit(first)
        }
        repeat(2) {
            val playback = source.singleUsePlayback()
            assertEquals(listOf(first), playback.toList())
            assertTrue(runCatching { playback.collect() }.exceptionOrNull() is IOException)
        }
        assertEquals(2, requests)
    }
}
