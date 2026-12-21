package me.rerere.rikkahub.data.ai.prompts

internal fun buildVoiceCallAudioTagPrompt(worldbook: String): String {
    if (worldbook.isBlank()) return """
        [VOICE_CALL_AUDIO_TAG_MODE]
        mode=DISABLED
        Do not output audio tags, emotion labels, sound directions, protocol markers, or JSON. Reply with spoken text only.
    """.trimIndent()

    return "[VOICE_CALL_AUDIO_TAG_PROTOCOL]\n" +
        "Output only the final speakable script. Follow these voice directions without explaining them.\n" +
        worldbook
}
