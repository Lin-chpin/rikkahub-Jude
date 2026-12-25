package me.rerere.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVadTrackerTest {
    private fun pcmChunk(amplitude: Short, durationMs: Int, sampleRate: Int = 16_000): ByteArray {
        val samples = sampleRate * durationMs / 1000
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            out[i * 2] = (amplitude.toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((amplitude.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun detectsSpeechStartIncludesPreRollAndCutsOffOnSilence() {
        val tracker = LocalVadTracker(
            sampleRate = 16_000,
            startThreshold = 0.03,
            continueThreshold = 0.02,
            startConfirmMs = 120L,
            silenceCutoffMs = 240L,
            minUtteranceMs = 200L,
            preRollMs = 120L,
        )
        val quiet = pcmChunk(100, 60)
        val loud = pcmChunk(4000, 60)

        assertEquals(LocalVadTracker.Event.None, tracker.onChunk(quiet))
        assertEquals(LocalVadTracker.Event.None, tracker.onChunk(loud))
        assertEquals(LocalVadTracker.Event.SpeechStarted, tracker.onChunk(loud))

        var ready: LocalVadTracker.Event.UtteranceReady? = null
        repeat(6) {
            val ev = tracker.onChunk(quiet)
            if (ev is LocalVadTracker.Event.UtteranceReady) ready = ev
        }
        assertNotNull(ready)
        // Includes pre-roll (120ms) + silence chunks up to cutoff (240ms)
        assertTrue(ready!!.durationMs >= 240L)
    }

    @Test
    fun bargeInMultiplierPreventsWeakEchoFromTriggering() {
        val tracker = LocalVadTracker(startThreshold = 0.03, startConfirmMs = 120L)
        val medium = pcmChunk(1800, 60) // ~0.055 RMS: above 0.03, below 0.03 * 2.6 = 0.078
        assertEquals(LocalVadTracker.Event.None, tracker.onChunk(medium, thresholdMultiplier = 2.6))
        assertEquals(LocalVadTracker.Event.None, tracker.onChunk(medium, thresholdMultiplier = 2.6))
        assertEquals(LocalVadTracker.Event.None, tracker.onChunk(medium, thresholdMultiplier = 2.6))
    }

    @Test
    fun manualCommitFlushesActiveUtterance() {
        val tracker = LocalVadTracker(startThreshold = 0.03, startConfirmMs = 120L, minUtteranceMs = 100L)
        val loud = pcmChunk(4000, 60)
        assertNull(tracker.commitCurrent())
        tracker.onChunk(loud)
        assertEquals(LocalVadTracker.Event.SpeechStarted, tracker.onChunk(loud))
        val flushed = tracker.commitCurrent()
        assertNotNull(flushed)
    }

    @Test
    fun derivesOpenAiTranscriptionEndpointFromRealtimeUrl() {
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            BatchFileTranscriber.deriveOpenAiTranscriptionUrl("wss://api.openai.com/v1/realtime?intent=transcription"),
        )
        assertEquals(
            "https://relay.example.com/v1/audio/transcriptions",
            BatchFileTranscriber.deriveOpenAiTranscriptionUrl("wss://relay.example.com/v1/realtime"),
        )
    }
}
