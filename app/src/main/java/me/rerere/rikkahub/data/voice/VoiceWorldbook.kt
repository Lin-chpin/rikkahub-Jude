package me.rerere.rikkahub.data.voice

import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.tts.provider.isSpeech26Model

internal fun TTSProviderSetting?.effectiveVoiceWorldbook(): String = when {
    this == null || (this is TTSProviderSetting.MiniMax && isSpeech26Model()) -> ""
    else -> voiceWorldbook.trim()
}
