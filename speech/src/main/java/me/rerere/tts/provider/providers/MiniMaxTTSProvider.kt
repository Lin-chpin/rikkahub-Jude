package me.rerere.tts.provider.providers

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.common.android.recordMiniMaxSpeech
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProvider
import me.rerere.tts.provider.TTSProviderKind
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.tts.provider.TTSResponseParsingException
import me.rerere.tts.provider.createTTSProviderSseFailure
import me.rerere.tts.provider.isSpeech26Model
import me.rerere.tts.provider.isSpeech28Model
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

private const val TAG = "MiniMaxTTSProvider"

class MiniMaxTTSProvider : TTSProvider<TTSProviderSetting.MiniMax> {
    private val httpClient = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override fun supportsStreaming(providerSetting: TTSProviderSetting.MiniMax): Boolean {
        return providerSetting.isSpeech26Model() || providerSetting.isSpeech28Model()
    }

    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.MiniMax,
        request: TTSRequest
    ): Flow<AudioChunk> = generateSpeechInternal(providerSetting, request, stream = false)

    override fun generateStreamingSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.MiniMax,
        request: TTSRequest
    ): Flow<AudioChunk> = generateSpeechInternal(providerSetting, request, stream = true)

    internal fun buildRequestBody(
        providerSetting: TTSProviderSetting.MiniMax,
        request: TTSRequest,
        stream: Boolean,
    ) = buildJsonObject {
        val model = providerSetting.model.trim()
        val voiceId = providerSetting.voiceId.trim()
        put("model", model)
        put("text", request.text)
        put("stream", stream)
        put("output_format", "hex")
        if (stream) {
            put("stream_options", buildJsonObject {
                put("exclude_aggregated_audio", true)
            })
        }
        providerSetting.languageBoost
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { put("language_boost", it) }
        put("voice_setting", buildJsonObject {
            put("voice_id", voiceId)
            put("speed", providerSetting.speed)
            (request.emotion ?: providerSetting.emotion)
                ?.trim()
                ?.takeIf {
                    it.isNotEmpty() &&
                        (providerSetting.isSpeech26Model() || providerSetting.isSpeech28Model())
                }
                ?.let { put("emotion", it) }
        })
    }

    private fun generateSpeechInternal(
        providerSetting: TTSProviderSetting.MiniMax,
        request: TTSRequest,
        stream: Boolean,
    ): Flow<AudioChunk> = flow {
        val apiKey = providerSetting.apiKey.trim()
        val baseUrl = providerSetting.baseUrl.trim().trimEnd('/')
        val model = providerSetting.model.trim()
        val voiceId = providerSetting.voiceId.trim()
        val trace = System.nanoTime() and Long.MAX_VALUE
        val timingId = trace.toString(16)
        require(apiKey.isNotEmpty()) { "MiniMax API key is required" }
        require(baseUrl.isNotEmpty()) { "MiniMax base URL is required" }
        require(model.isNotEmpty()) { "MiniMax model is required" }
        require(request.text.isNotBlank()) { "MiniMax text is required" }
        require(voiceId.isNotEmpty()) { "MiniMax voice ID is required" }
        require(providerSetting.speed in TTSProviderSetting.MiniMax.MIN_SPEED..TTSProviderSetting.MiniMax.MAX_SPEED) {
            "MiniMax speed must be between ${TTSProviderSetting.MiniMax.MIN_SPEED} and ${TTSProviderSetting.MiniMax.MAX_SPEED}"
        }

        val requestBody = buildRequestBody(providerSetting, request, stream)

        val requestStartedAtNanos = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - requestStartedAtNanos) / 1_000_000
        Log.i(TAG, "tts_timing trace=$timingId stage=request_started elapsedMs=${elapsedMs()} model=$model chars=${request.text.length} stream=$stream")

        val httpRequest = Request.Builder()
            .url("$baseUrl/t2a_v2")
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
            .build()

        val speechStream = MiniMaxSpeechStream()
        try {
            suspend fun kotlinx.coroutines.flow.FlowCollector<AudioChunk>.emitMiniMaxChunk(chunk: MiniMaxAudioChunk) {
                if (speechStream.chunks == 1) {
                    Log.i(TAG, "tts_timing trace=$timingId stage=first_audio_bytes_received elapsedMs=${elapsedMs()} bytes=${chunk.audioBytes.size}")
                }
                emit(
                    AudioChunk(
                        data = chunk.audioBytes,
                        format = AudioFormat.MP3,
                        sampleRate = 32000,
                        isLast = false,
                        metadata = mapOf(
                            "provider" to "minimax",
                            "model" to model,
                            "voice" to voiceId,
                            "status" to chunk.status.toString(),
                            "ced" to chunk.ced,
                            "timing_id" to timingId,
                        )
                    )
                )
            }
            if (stream) {
                speechStream.audio(httpClient, httpRequest).collect { chunk -> emitMiniMaxChunk(chunk) }
            } else {
                val chunk = speechStream.decodeSingleResponse(httpClient, httpRequest)
                emitMiniMaxChunk(chunk)
            }
            emit(AudioChunk(byteArrayOf(), AudioFormat.MP3, sampleRate = 32000, isLast = true,
                metadata = mapOf("provider" to "minimax")))
        } finally {
            recordMiniMaxSpeech(
                trace, speechStream.outcome, speechStream.format, speechStream.httpStatus, speechStream.providerCode,
                speechStream.packetStatus, speechStream.chunks, speechStream.bytes, elapsedMs(),
            )
            Log.i(TAG, "tts_timing trace=$timingId stage=${speechStream.outcome} elapsedMs=${elapsedMs()} chunks=${speechStream.chunks} bytes=${speechStream.bytes} stream=$stream")
        }
    }
}
