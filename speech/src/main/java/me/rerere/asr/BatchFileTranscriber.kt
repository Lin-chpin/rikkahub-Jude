package me.rerere.asr

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.asr.providers.VolcengineASRController
import me.rerere.asr.providers.framePayloadFits
import me.rerere.asr.providers.sessionUpdateEvent
import me.rerere.asr.providers.websocketEndpoint
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

private const val TAG = "BatchFileTranscriber"
private const val BATCH_ASR_TIMEOUT_MS = 15_000L
private const val TARGET_SAMPLE_RATE = 16_000

/**
 * Transcribes a recorded local audio file using the user's configured [ASRProviderSetting].
 */
object BatchFileTranscriber {
    suspend fun transcribe(
        file: File,
        provider: ASRProviderSetting,
        httpClient: OkHttpClient,
    ): Result<String> = withContext(Dispatchers.IO) {
        if (!file.exists() || file.length() == 0L) {
            return@withContext Result.failure(IllegalArgumentException("Audio file missing or empty"))
        }
        val client = httpClient.newBuilder()
            .callTimeout(BATCH_ASR_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(BATCH_ASR_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
        try {
            val text = when (provider) {
                is ASRProviderSetting.OpenAIRealtime -> transcribeOpenAi(file, provider, client)
                is ASRProviderSetting.ElevenLabsRealtime -> transcribeElevenLabs(file, provider, client)
                is ASRProviderSetting.DashScope -> transcribeDashScope(file, provider, client)
                is ASRProviderSetting.Volcengine -> transcribeVolcengine(file, provider, client)
            }.trim()
            if (text.isBlank()) Result.failure(IllegalStateException("Empty transcript"))
            else Result.success(text)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Log.w(TAG, "Batch transcription failed provider=${provider::class.simpleName} cause=${error::class.simpleName}")
            Result.failure(error)
        }
    }

    internal fun deriveOpenAiTranscriptionUrl(websocketUrl: String): String {
        val trimmed = websocketUrl.trim()
        val httpBase = trimmed
            .replaceFirst(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")
            .replaceFirst(Regex("^ws://", RegexOption.IGNORE_CASE), "http://")
            .substringBefore('?')
            .trimEnd('/')
        val root = when {
            httpBase.endsWith("/realtime") -> httpBase.removeSuffix("/realtime")
            httpBase.contains("/v1/") -> httpBase.substringBefore("/v1/") + "/v1"
            else -> httpBase
        }
        return "$root/audio/transcriptions"
    }

    private fun transcribeOpenAi(
        file: File,
        provider: ASRProviderSetting.OpenAIRealtime,
        client: OkHttpClient,
    ): String {
        require(provider.apiKey.isNotBlank()) { "OpenAI ASR apiKey is blank" }
        val url = deriveOpenAiTranscriptionUrl(provider.websocketUrl)
        val mime = guessMime(file)
        val model = provider.model.trim().takeIf {
            it.isNotBlank() && !it.contains("realtime", ignoreCase = true)
        } ?: "whisper-1"
        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", file.name, file.asRequestBody(mime.toMediaType()))
            .addFormDataPart("model", model)
        if (provider.language.isNotBlank()) {
            bodyBuilder.addFormDataPart("language", provider.language.trim())
        }
        if (provider.prompt.isNotBlank()) {
            bodyBuilder.addFormDataPart("prompt", provider.prompt.trim())
        }
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${provider.apiKey.trim()}")
            .post(bodyBuilder.build())
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body.string()
            if (!response.isSuccessful) {
                error("OpenAI transcription HTTP ${response.code}")
            }
            return JSONObject(raw).optString("text", "")
        }
    }

    private fun transcribeElevenLabs(
        file: File,
        provider: ASRProviderSetting.ElevenLabsRealtime,
        client: OkHttpClient,
    ): String {
        require(provider.apiKey.isNotBlank()) { "ElevenLabs ASR apiKey is blank" }
        val mime = guessMime(file)
        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", file.name, file.asRequestBody(mime.toMediaType()))
            .addFormDataPart("model_id", "scribe_v1")
        if (provider.language.isNotBlank()) {
            bodyBuilder.addFormDataPart("language_code", provider.language.trim())
        }
        val request = Request.Builder()
            .url("https://api.elevenlabs.io/v1/speech-to-text")
            .addHeader("xi-api-key", provider.apiKey.trim())
            .post(bodyBuilder.build())
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body.string()
            if (!response.isSuccessful) {
                error("ElevenLabs transcription HTTP ${response.code}")
            }
            return JSONObject(raw).optString("text", "")
        }
    }

    private suspend fun transcribeDashScope(
        file: File,
        provider: ASRProviderSetting.DashScope,
        client: OkHttpClient,
    ): String {
        require(provider.apiKey.isNotBlank()) { "DashScope ASR apiKey is blank" }
        val pcm = readFileAsPcm16kMono(file) ?: error("Unable to decode audio file to PCM")
        val done = CompletableDeferred<String>()
        val completed = mutableListOf<String>()
        val partials = linkedMapOf<String, String>()
        val sessionProvider = provider.copy(sampleRate = TARGET_SAMPLE_RATE, vadThreshold = 0f)
        val request = Request.Builder()
            .url(sessionProvider.websocketEndpoint())
            .addHeader("Authorization", "Bearer ${provider.apiKey.trim()}")
            .addHeader("OpenAI-Beta", "realtime=v1")
            .build()
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(sessionProvider.sessionUpdateEvent().toString())
                val chunkBytes = 6400 // 200ms at 16kHz 16-bit mono
                var offset = 0
                while (offset < pcm.size) {
                    val end = (offset + chunkBytes).coerceAtMost(pcm.size)
                    val encoded = Base64.encodeToString(pcm, offset, end - offset, Base64.NO_WRAP)
                    webSocket.send(
                        JSONObject()
                            .put("event_id", "evt_$offset")
                            .put("type", "input_audio_buffer.append")
                            .put("audio", encoded)
                            .toString()
                    )
                    offset = end
                }
                webSocket.send(
                    JSONObject()
                        .put("event_id", "evt_commit")
                        .put("type", "input_audio_buffer.commit")
                        .toString()
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val event = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (event.optString("type")) {
                    "conversation.item.input_audio_transcription.delta" -> {
                        val id = event.optString("item_id", "default")
                        partials[id] = (partials[id] ?: "") + event.optString("delta")
                    }
                    "conversation.item.input_audio_transcription.text" -> {
                        val id = event.optString("item_id", "default")
                        partials[id] = event.optString("text")
                    }
                    "conversation.item.input_audio_transcription.completed" -> {
                        val id = event.optString("item_id", "default")
                        val transcript = event.optString("transcript").trim()
                        partials.remove(id)
                        if (transcript.isNotEmpty()) completed += transcript
                        done.complete(completed.joinToString(" "))
                    }
                    "error", "conversation.item.input_audio_transcription.failed" -> {
                        done.completeExceptionally(IllegalStateException("DashScope ASR error"))
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!done.isCompleted) done.completeExceptionally(t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!done.isCompleted) {
                    done.complete((completed + partials.values).filter { it.isNotBlank() }.joinToString(" "))
                }
            }
        })
        return try {
            withTimeoutOrNull(BATCH_ASR_TIMEOUT_MS) { done.await() }
                ?: (completed + partials.values).filter { it.isNotBlank() }.joinToString(" ")
        } finally {
            runCatching { socket.close(1000, "done") }
        }
    }

    private suspend fun transcribeVolcengine(
        file: File,
        provider: ASRProviderSetting.Volcengine,
        client: OkHttpClient,
    ): String {
        require(provider.apiKey.isNotBlank()) { "Volcengine ASR apiKey is blank" }
        val pcm = readFileAsPcm16kMono(file) ?: error("Unable to decode audio file to PCM")
        val done = CompletableDeferred<String>()
        var lastText = ""
        val request = Request.Builder()
            .url(provider.websocketUrl)
            .addHeader("X-Api-Key", provider.apiKey.trim())
            .addHeader("X-Api-Resource-Id", provider.resourceId)
            .addHeader("X-Api-Request-Id", Uuid.random().toString())
            .addHeader("X-Api-Sequence", "-1")
            .build()
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val audio = JSONObject()
                    .put("format", "pcm")
                    .put("rate", TARGET_SAMPLE_RATE)
                    .put("bits", 16)
                    .put("channel", 1)
                if (provider.language.isNotBlank()) audio.put("language", provider.language.trim())
                val initPayload = JSONObject()
                    .put("user", JSONObject().put("uid", "rikkahub"))
                    .put("audio", audio)
                    .put(
                        "request",
                        JSONObject()
                            .put("model_name", "bigmodel")
                            .put("enable_itn", true)
                            .put("enable_punc", true)
                            .put("show_utterances", true)
                            .put("result_type", "full")
                    )
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                webSocket.send(
                    VolcengineASRController.buildFrame(
                        messageType = VolcengineASRController.MSG_FULL_CLIENT_REQUEST,
                        flags = 0x00,
                        serialization = VolcengineASRController.SER_JSON,
                        compression = VolcengineASRController.COMP_GZIP,
                        payload = VolcengineASRController.gzipCompress(initPayload),
                    ).toByteString()
                )
                val chunkBytes = 6400
                var offset = 0
                while (offset < pcm.size) {
                    val end = (offset + chunkBytes).coerceAtMost(pcm.size)
                    val isLast = end >= pcm.size
                    webSocket.send(
                        VolcengineASRController.buildFrame(
                            messageType = VolcengineASRController.MSG_AUDIO_ONLY,
                            flags = if (isLast) VolcengineASRController.FLAG_LAST_PACKET else 0x00,
                            serialization = VolcengineASRController.SER_NONE,
                            compression = VolcengineASRController.COMP_NONE,
                            payload = pcm.copyOfRange(offset, end),
                        ).toByteString()
                    )
                    offset = end
                }
                if (pcm.isEmpty()) {
                    webSocket.send(
                        VolcengineASRController.buildFrame(
                            messageType = VolcengineASRController.MSG_AUDIO_ONLY,
                            flags = VolcengineASRController.FLAG_LAST_PACKET,
                            serialization = VolcengineASRController.SER_NONE,
                            compression = VolcengineASRController.COMP_NONE,
                            payload = ByteArray(0),
                        ).toByteString()
                    )
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val data = bytes.toByteArray()
                if (data.size < 4) return
                val messageType = (data[1].toInt() ushr 4) and 0x0F
                val messageFlags = data[1].toInt() and 0x0F
                val compression = data[2].toInt() and 0x0F
                var offset = 4
                when (messageType) {
                    0x09 -> {
                        val isLast = (messageFlags and VolcengineASRController.FLAG_LAST_PACKET) != 0
                        if ((messageFlags and 0x01) != 0) offset += 4
                        if (offset + 4 > data.size) return
                        val payloadSize = ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int
                        offset += 4
                        if (payloadSize <= 0 || !framePayloadFits(data.size, offset, payloadSize)) return
                        var payload = data.copyOfRange(offset, offset + payloadSize)
                        if (compression == VolcengineASRController.COMP_GZIP) {
                            payload = runCatching { VolcengineASRController.gzipDecompress(payload) }.getOrNull() ?: return
                        }
                        val json = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return
                        val text = json.optJSONObject("result")?.optString("text", "").orEmpty().trim()
                        if (text.isNotEmpty()) lastText = text
                        if (isLast && !done.isCompleted) done.complete(lastText)
                    }
                    0x0F -> {
                        if (!done.isCompleted) done.completeExceptionally(IllegalStateException("Volcengine ASR error"))
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!done.isCompleted) done.completeExceptionally(t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!done.isCompleted) done.complete(lastText)
            }
        })
        return try {
            withTimeoutOrNull(BATCH_ASR_TIMEOUT_MS) { done.await() } ?: lastText
        } finally {
            runCatching { socket.close(1000, "done") }
        }
    }

    private fun guessMime(file: File): String = when (file.extension.lowercase()) {
        "wav", "wave" -> "audio/wav"
        "mp3" -> "audio/mpeg"
        "m4a", "mp4" -> "audio/mp4"
        "aac" -> "audio/aac"
        "ogg", "opus", "oga" -> "audio/ogg"
        "flac" -> "audio/flac"
        else -> "audio/mp4"
    }

    internal fun readFileAsPcm16kMono(file: File): ByteArray? = runCatching {
        if (file.extension.lowercase() in setOf("wav", "wave")) {
            val bytes = file.readBytes()
            if (bytes.size > 44 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF") {
                val sampleRate = ByteBuffer.wrap(bytes, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
                val channels = ByteBuffer.wrap(bytes, 22, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt().coerceAtLeast(1)
                val pcm = bytes.copyOfRange(44, bytes.size)
                return resampleTo16kMono(pcm, sampleRate, channels)
            }
        }
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (trackIndex < 0 || inputFormat == null) return null
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return null
            extractor.selectTrack(trackIndex)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()

            val out = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var rate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(10_000L)
                    if (idx >= 0) {
                        val buf = codec.getInputBuffer(idx)
                        val size = if (buf != null) extractor.readSampleData(buf, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(idx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(idx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    outIdx >= 0 -> {
                        val buf = codec.getOutputBuffer(outIdx)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            buf.get(chunk)
                            out.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
            val raw = out.toByteArray()
            if (raw.isEmpty()) null else resampleTo16kMono(raw, rate, channels)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }.getOrNull()

    private fun resampleTo16kMono(pcm: ByteArray, srcRate: Int, srcChannels: Int): ByteArray {
        val channels = srcChannels.coerceAtLeast(1)
        val frames = pcm.size / (2 * channels)
        if (frames <= 0) return ByteArray(0)
        val mono = ShortArray(frames) { frame ->
            var sum = 0
            val base = frame * channels * 2
            for (ch in 0 until channels) {
                val idx = base + ch * 2
                sum += ((pcm[idx + 1].toInt() shl 8) or (pcm[idx].toInt() and 0xFF)).toShort()
            }
            (sum / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        val resampled = if (srcRate == TARGET_SAMPLE_RATE || srcRate <= 0) {
            mono
        } else {
            val outLen = ((frames.toLong() * TARGET_SAMPLE_RATE) / srcRate).toInt().coerceAtLeast(1)
            val ratio = srcRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
            ShortArray(outLen) { i ->
                val pos = i * ratio
                val i0 = pos.toInt().coerceIn(0, mono.lastIndex)
                val i1 = (i0 + 1).coerceAtMost(mono.lastIndex)
                val frac = pos - i0
                (mono[i0] + (mono[i1] - mono[i0]) * frac)
                    .toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
        }
        val result = ByteArray(resampled.size * 2)
        for (i in resampled.indices) {
            val v = resampled[i].toInt()
            result[i * 2] = (v and 0xFF).toByte()
            result[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return result
    }
}
