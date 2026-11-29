package me.rerere.rikkahub.data.ai.prompts

import me.rerere.rikkahub.data.voice.VoiceCallAudioTagFormat
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallAudioTagPromptTest {
    @Test
    fun sharesDirectorGuidanceBetweenVoiceCallsAndVoiceBars() {
        val voiceCallPrompt = buildVoiceCallRealtimeAudioTagPrompt(VoiceCallAudioTagFormat.ELEVEN_LABS_V3)
        val voiceBarPrompt = buildElevenLabsVoiceDirectorGuidance()

        assertTrue(voiceCallPrompt.contains("[trying not to laugh]"))
        assertTrue(voiceBarPrompt.contains("[trying not to laugh]"))
        assertTrue(voiceCallPrompt.contains(voiceBarPrompt))
    }

    @Test
    fun enforcesEnglishTagsAfterCustomWorldbookPrompt() {
        val customPrompt = "中文世界书：请把声音标签写成中文。"
        val guidance = buildElevenLabsVoiceDirectorGuidance(customPrompt)

        assertTrue(guidance.startsWith(customPrompt))
        assertTrue(guidance.contains("Every ElevenLabs audio tag must be written in English"))
        assertTrue(guidance.contains("Keep spoken dialogue in its natural language"))
    }

    @Test
    fun directorGuidanceEncouragesExpressiveTags() {
        val guidance = buildElevenLabsVoiceDirectorGuidance()

        assertFalse(guidance.contains("70% plain conversational delivery"))
        assertTrue(guidance.contains("Do not leave spoken replies flat"))
    }
}
