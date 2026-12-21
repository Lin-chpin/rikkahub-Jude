package me.rerere.rikkahub.data.voice

import me.rerere.tts.provider.TTSProviderSetting

/** Controls where voice-call emotion/audio markers are produced. */
enum class VoiceCallAudioTagMode {
    DISABLED,
    REALTIME_MODEL,
}

internal fun VoiceCallAudioTagMode.forVoiceCallProvider(
    provider: TTSProviderSetting?,
): VoiceCallAudioTagMode = when {
    provider.effectiveVoiceWorldbook().isNotBlank() -> VoiceCallAudioTagMode.REALTIME_MODEL
    else -> VoiceCallAudioTagMode.DISABLED
}
