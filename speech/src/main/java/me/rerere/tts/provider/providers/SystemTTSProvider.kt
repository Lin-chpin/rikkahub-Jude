package me.rerere.tts.provider.providers

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.common.android.appTempFolder
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProvider
import me.rerere.tts.provider.TTSProviderSetting
import java.io.File
import java.util.Locale
import java.util.UUID

private const val TAG = "SystemTTSProvider"

class SystemTTSProvider : TTSProvider<TTSProviderSetting.SystemTTS> {
    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.SystemTTS,
        request: TTSRequest
    ): Flow<AudioChunk> = flow {
        val utteranceId = UUID.randomUUID().toString()
        val audioFile = File(context.appTempFolder, "tts_$utteranceId.wav")
        val initialized = CompletableDeferred<Int>()
        val tts = TextToSpeech(context) { initialized.complete(it) }
        val audioData = try {
            check(initialized.await() == TextToSpeech.SUCCESS) { "Failed to initialize TextToSpeech engine" }
            val locale = Locale.getDefault()
            if (tts.setLanguage(locale) < 0) Log.w(TAG, "Language $locale not supported")
            tts.setSpeechRate(providerSetting.speechRate)
            tts.setPitch(providerSetting.pitch)

            val done = CompletableDeferred<Unit>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    done.complete(Unit)
                }

                override fun onError(utteranceId: String?) {
                    done.completeExceptionally(IllegalStateException("TTS synthesis failed"))
                }
            })
            check(tts.synthesizeToFile(request.text, null, audioFile, utteranceId) == TextToSpeech.SUCCESS) {
                "Failed to start TTS synthesis"
            }
            done.await()
            withContext(Dispatchers.IO) { audioFile.readBytes() }
        } finally {
            runCatching { tts.stop() }
            runCatching { tts.shutdown() }
            audioFile.delete()
        }

        emit(
            AudioChunk(
                data = audioData,
                format = me.rerere.tts.model.AudioFormat.WAV,
                isLast = true,
                metadata = mapOf(
                    "provider" to "system",
                    "speechRate" to providerSetting.speechRate.toString(),
                    "pitch" to providerSetting.pitch.toString()
                )
            )
        )
    }
}
