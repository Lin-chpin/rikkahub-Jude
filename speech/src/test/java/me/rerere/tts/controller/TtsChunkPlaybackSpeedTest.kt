package me.rerere.tts.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TtsChunkPlaybackSpeedTest {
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
