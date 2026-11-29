package me.rerere.rikkahub.data.voice

import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.tts.provider.isElevenLabsV4Family
import me.rerere.tts.provider.supportsElevenLabsAudioTags

/** Controls where voice-call emotion/audio markers are produced. */
enum class VoiceCallAudioTagMode {
    DISABLED,
    REALTIME_MODEL,
}

/** Enables inline tags only for speech providers that accept them. */
internal fun VoiceCallAudioTagMode.forVoiceCallProvider(
    provider: TTSProviderSetting?,
): VoiceCallAudioTagMode = when {
    provider?.isElevenLabsV4Family() == true || provider?.supportsElevenLabsAudioTags() == true ->
        VoiceCallAudioTagMode.REALTIME_MODEL
    provider is TTSProviderSetting.MiniMax &&
        provider.model.trim().lowercase() in setOf("speech-2.8-hd", "speech-2.8-turbo") ->
        VoiceCallAudioTagMode.DISABLED
    else -> VoiceCallAudioTagMode.DISABLED
}
