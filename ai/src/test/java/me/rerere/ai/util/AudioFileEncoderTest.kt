package me.rerere.ai.util

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.supportsAudioInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AudioFileEncoderTest {
    @Test
    fun guessAudioFormatDetectsMagicBytesAndExtensions() {
        val dir = Files.createTempDirectory("audio-fmt-test").toFile()
        try {
            val wav = File(dir, "sample.bin").apply {
                writeBytes(wrapPcmAsWav(ByteArray(320), sampleRate = 16_000))
            }
            assertEquals("audio/wav" to "wav", wav.guessAudioFormat())

            val m4a = File(dir, "clip.bin").apply {
                writeBytes(byteArrayOf(0, 0, 0, 0x18) + "ftypM4A ".toByteArray(Charsets.US_ASCII) + ByteArray(8))
            }
            assertEquals("audio/mp4" to "mp4", m4a.guessAudioFormat())

            val mp3 = File(dir, "track.bin").apply {
                writeBytes("ID3".toByteArray(Charsets.US_ASCII) + ByteArray(16))
            }
            assertEquals("audio/mpeg" to "mp3", mp3.guessAudioFormat())

            val ogg = File(dir, "voice.bin").apply {
                writeBytes("OggS".toByteArray(Charsets.US_ASCII) + ByteArray(16))
            }
            assertEquals("audio/ogg" to "ogg", ogg.guessAudioFormat())

            val aac = File(dir, "raw.bin").apply {
                writeBytes(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0, 0, 0, 0))
            }
            assertEquals("audio/aac" to "aac", aac.guessAudioFormat())

            val extFallback = File(dir, "note.m4a").apply {
                writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            assertEquals("audio/mp4" to "mp4", extFallback.guessAudioFormat())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun wrapPcmAsWavWritesValidRiffHeader() {
        val pcm = ByteArray(640)
        val wav = wrapPcmAsWav(pcm, sampleRate = 16_000, channels = 1, bitsPerSample = 16)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
    }

    @Test
    fun supportsAudioInputFollowsRegistryAndManualModality() {
        assertTrue(Model(modelId = "gemini-4-neon").supportsAudioInput())
        assertTrue(Model(modelId = "gemini-2.5-flash").supportsAudioInput())
        assertTrue(Model(modelId = "gpt-4o-audio-preview").supportsAudioInput())
        assertTrue(Model(modelId = "qwen2.5-omni-7b").supportsAudioInput())
        assertFalse(Model(modelId = "deepseek-chat").supportsAudioInput())
        assertTrue(Model(modelId = "custom-omni", inputModalities = listOf(Modality.TEXT, Modality.AUDIO)).supportsAudioInput())
    }

    @Test
    fun parseOpenAIModelsReadsAudioModalityFromApi() {
        val json = """
            {
              "data": [
                {"id": "new-flagship-chat", "input_modalities": ["text", "image", "audio"]},
                {"id": "flag-audio-model", "supports_audio": true},
                {"id": "plain-text-model", "input_modalities": ["text"]}
              ]
            }
        """.trimIndent()
        val parsed = me.rerere.ai.provider.providers.openai.parseOpenAIModels(json)
        assertTrue(Modality.AUDIO in parsed[0].inputModalities)
        assertTrue(Modality.IMAGE in parsed[0].inputModalities)
        assertTrue(Modality.AUDIO in parsed[1].inputModalities)
        assertFalse(Modality.AUDIO in parsed[2].inputModalities)
    }
}
