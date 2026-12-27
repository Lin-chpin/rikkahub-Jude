package me.rerere.rikkahub.data.voice

import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.ChatVoiceAudioSegment
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.service.sanitizeVoiceCallTextForSpeech
import me.rerere.rikkahub.utils.toChatTtsText
import me.rerere.tts.controller.TextChunker
import me.rerere.tts.controller.TtsChunk
import me.rerere.tts.controller.TtsSynthesizer
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.provider.TTSManager
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.tts.provider.isElevenLabsV4Family

class ChatVoiceReplyAudioGenerator(
    ttsManager: TTSManager,
    private val filesManager: FilesManager,
) {
    private val chunker = TextChunker(maxChunkLength = 160)
    private val synthesizer = TtsSynthesizer(ttsManager)

    suspend fun generate(
        text: String,
        provider: TTSProviderSetting,
        englishOnly: Boolean,
        onlyReadQuoted: Boolean,
    ): List<ChatVoiceReplyAudioGroup> {
        val speechText = text
            .withoutVoicePaceMarkers()
            .sanitizeVoiceCallTextForSpeech()
            .toChatTtsText(
                ttsOnlyReadQuoted = onlyReadQuoted,
                ttsEnglishOnly = englishOnly,
            )
        val chunks = if (provider is TTSProviderSetting.MiniMax) {
            miniMaxChatVoiceReplyChunks(speechText)
        } else if (provider.isElevenLabsV4Family()) {
            elevenLabsV4ChatVoiceReplyChunks(speechText)
        } else {
            splitVoiceCallAudioTaggingSegments(speechText).flatMap(chunker::split)
        }
        if (chunks.isEmpty()) throw ChatVoiceReplyGenerationException(ChatVoiceReplyErrorCode.EMPTY_TEXT)

        val audioSegments = mutableListOf<ChatVoiceAudioSegment>()
        try {
            chunks.forEach { chunk ->
                val response = synthesizer.synthesize(provider, chunk)
                if (response.audioData.isEmpty()) {
                    throw ChatVoiceReplyGenerationException(ChatVoiceReplyErrorCode.EMPTY_AUDIO)
                }
                currentCoroutineContext().ensureActive()
                try {
                    // Track each file before cancellation can interrupt the caller.
                    withContext(NonCancellable) {
                        val file = filesManager.saveUploadFromBytes(
                            bytes = response.audioData,
                            displayName = "chat-voice-message",
                            mimeType = response.format.toMimeType(),
                        )
                        audioSegments += ChatVoiceAudioSegment(
                            text = chunk.text,
                            audioUri = filesManager.getFile(file).toUri().toString(),
                            format = response.format.name,
                            sampleRate = response.sampleRate,
                        )
                    }
                } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                    throw ChatVoiceReplyGenerationException(ChatVoiceReplyErrorCode.AUDIO_STORAGE, error)
                }
            }
            currentCoroutineContext().ensureActive()
        } catch (error: Throwable) {
            discard(audioSegments)
            throw error
        }
        return listOf(ChatVoiceReplyAudioGroup(speechText, audioSegments))
    }

    internal suspend fun discard(audioSegments: List<ChatVoiceAudioSegment>) {
        if (audioSegments.isEmpty()) return
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) {
                runCatching { filesManager.deleteChatFiles(audioSegments.map { it.audioUri.toUri() }) }
                    .onFailure { Log.w("ChatVoiceReply", "Audio cleanup failed type=${it::class.simpleName}") }
            }
        }
    }
}

internal class ChatVoiceReplyGenerationException(
    val errorCode: ChatVoiceReplyErrorCode,
    cause: Throwable? = null,
) : IllegalStateException(errorCode.name, cause)

private const val ELEVENLABS_V4_SINGLE_REQUEST_MAX_CHARS = 10_000
private const val MINIMAX_SINGLE_REQUEST_MAX_CHARS = 9_999

internal fun elevenLabsV4ChatVoiceReplyChunks(text: String): List<TtsChunk> =
    splitChatVoiceReplyByLimit(text, ELEVENLABS_V4_SINGLE_REQUEST_MAX_CHARS)

internal fun miniMaxChatVoiceReplyChunks(text: String): List<TtsChunk> =
    splitChatVoiceReplyByLimit(text, MINIMAX_SINGLE_REQUEST_MAX_CHARS)

private fun splitChatVoiceReplyByLimit(text: String, maxChars: Int): List<TtsChunk> {
    if (text.isBlank()) return emptyList()
    val chunks = mutableListOf<TtsChunk>()
    var start = 0
    while (start < text.length) {
        val limit = minOf(start + maxChars, text.length)
        val boundary = if (limit < text.length) {
            text.lastIndexOfAny(charArrayOf('\n', '。', '！', '？', '.', '!', '?', '；', ';', ' ', '\t'), limit - 1)
                .takeIf { it >= start + maxChars / 2 }
                ?.plus(1)
        } else null
        val end = (boundary ?: limit).let { candidate ->
            if (candidate == limit && limit < text.length &&
                Character.isHighSurrogate(text[limit - 1]) && Character.isLowSurrogate(text[limit])
            ) limit - 1 else candidate
        }
        chunks += TtsChunk(index = chunks.size, text = text.substring(start, end))
        start = end
    }
    return chunks
}

data class ChatVoiceReplyAudioGroup(
    val text: String,
    val audioSegments: List<ChatVoiceAudioSegment>,
)

private fun AudioFormat.toMimeType(): String = when (this) {
    AudioFormat.MP3 -> "audio/mpeg"
    AudioFormat.WAV -> "audio/wav"
    AudioFormat.OGG -> "audio/ogg"
    AudioFormat.AAC -> "audio/aac"
    AudioFormat.OPUS -> "audio/opus"
    AudioFormat.PCM -> "audio/pcm"
}
