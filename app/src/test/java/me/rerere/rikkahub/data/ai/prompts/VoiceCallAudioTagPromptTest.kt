package me.rerere.rikkahub.data.ai.prompts

import me.rerere.rikkahub.data.voice.VoiceCallAudioTagMode
import me.rerere.rikkahub.data.voice.effectiveVoiceWorldbook
import me.rerere.rikkahub.data.voice.forVoiceCallProvider
import me.rerere.tts.provider.TTSProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallAudioTagPromptTest {
    @Test
    fun customWorldbookDoesNotForceEnglishTagsOrEmotionMarkers() {
        val book = "Use (laughs) for a short laugh."
        val prompt = buildVoiceCallAudioTagPrompt(book)
        assertTrue(prompt.endsWith(book))
        assertFalse(prompt.contains("ElevenLabs"))
        assertFalse(prompt.contains("English"))
        assertFalse(prompt.contains("__VOICE_CALL_EMOTION__"))
        assertFalse(prompt.contains("spoken text only"))
    }

    @Test
    fun switchingModelsKeepsTheBookButDisablesItForMiniMax26() {
        val book = "Use (chuckle)"
        for (variant in listOf("hd", "turbo")) {
            val enabled = TTSProviderSetting.MiniMax(model = "speech-2.8-$variant", voiceWorldbook = book)
            val disabled = enabled.copy(model = "speech-2.6-$variant")
            assertEquals(book, disabled.voiceWorldbook)
            assertEquals(book, enabled.effectiveVoiceWorldbook())
            assertEquals(VoiceCallAudioTagMode.REALTIME_MODEL, VoiceCallAudioTagMode.DISABLED.forVoiceCallProvider(enabled))
            assertEquals(VoiceCallAudioTagMode.DISABLED, VoiceCallAudioTagMode.DISABLED.forVoiceCallProvider(disabled))
            val prompt = buildVoiceCallAudioTagPrompt(disabled.effectiveVoiceWorldbook())
            assertTrue(prompt.contains("spoken text only"))
            assertFalse(prompt.contains(book))
        }
    }

    @Test
    fun blankAndClearedBooksNeverRestoreDefaultTagGuidance() {
        listOf(null, TTSProviderSetting.ElevenLabs(), TTSProviderSetting.MiniMax(voiceWorldbook = "  ")).forEach {
            assertEquals(VoiceCallAudioTagMode.DISABLED, VoiceCallAudioTagMode.DISABLED.forVoiceCallProvider(it))
            val prompt = buildVoiceCallAudioTagPrompt(it.effectiveVoiceWorldbook())
            assertTrue(prompt.contains("spoken text only"))
            assertFalse(prompt.contains("ElevenLabs"))
        }
    }
}
