package me.rerere.rikkahub.data.ai.prompts

import me.rerere.rikkahub.data.voice.VoiceCallAudioTagFormat
import me.rerere.tts.provider.TTSProviderSetting

/**
 * Prompt used by the primary voice-call reply when tags are produced inline.
 */
internal fun buildVoiceCallRealtimeAudioTagPrompt(
    format: VoiceCallAudioTagFormat,
    voiceDirectorPrompt: String = DEFAULT_ELEVENLABS_VOICE_DIRECTOR_PROMPT,
): String {
    return when (format) {
        VoiceCallAudioTagFormat.ELEVEN_LABS_V3,
        VoiceCallAudioTagFormat.ELEVEN_LABS_V4,
            -> {
            """
            [VOICE_CALL_AUDIO_TAG_PROTOCOL]
            ${buildElevenLabsVoiceDirectorGuidance(voiceDirectorPrompt)}
            Output only the final speakable script with inline square-bracketed audio directions. Do not
            explain tags or your process. Do not output analysis, Markdown, code fences, angle-bracket
            control markers, visual actions, or unspoken narration.
            """.trimIndent()
        }

        VoiceCallAudioTagFormat.MINIMAX_SPEECH_2_8 -> {
            val allowedEmotions = TTSProviderSetting.MiniMax.GLOBAL_EMOTION_OPTIONS
                .filter { it != "whipser" }
                .joinToString("|")
            """
            [VOICE_CALL_EMOTION_PROTOCOL]
            Choose exactly one overall emotion from this fixed catalog: $allowedEmotions.
            Put it exactly once on the first line as __VOICE_CALL_EMOTION__: <catalog value>, then write the spoken reply. Do not invent values, add inline audio tags, or output JSON. The marker is a control label shown in the call bubble and removed before speech synthesis.
            """.trimIndent()
        }
    }
}
