package me.rerere.asr.providers

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.rerere.asr.ASRUtterance
import me.rerere.asr.ASRController
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.isExpectedAsrWebSocketClosure
import me.rerere.asr.realtimeAsrErrorMessage
import me.rerere.asr.asrHandshakeErrorCode
import me.rerere.asr.realtimeAsrWebSocketClosedMessage
import me.rerere.asr.appendAmplitude
import me.rerere.asr.calculateRmsAmplitude
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.uuid.Uuid

private const val TAG = "VolcengineASR"
private const val MAX_WEBSOCKET_QUEUE_BYTES = 100_000L

internal fun framePayloadFits(dataSize: Int, offset: Int, payloadSize: Int): Boolean =
    dataSize >= 0 && offset >= 0 && offset <= dataSize && payloadSize >= 0 && payloadSize <= dataSize - offset

class VolcengineASRController(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val provider: ASRProviderSetting.Volcengine
) : ASRController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(ASRState(isAvailable = true))
    override val state: StateFlow<ASRState> = _state.asStateFlow()

    private var webSocket: WebSocket? = null
    private var recorderJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var onTranscriptChange: ((String) -> Unit)? = null
    private var onUtterance: ((ASRUtterance) -> Unit)? = null
    private var lastText = ""

    override fun start(
        onTranscriptChange: (String) -> Unit,
        onUtterance: ((ASRUtterance) -> Unit)?,
    ) {
        if (state.value.isRecording) return
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            setError("请先授予麦克风权限。")
            return
        }

        webSocket?.cancel()
        this.onTranscriptChange = onTranscriptChange
        this.onUtterance = onUtterance
        lastText = ""
        _state.update {
            ASRState(
                status = ASRStatus.Connecting,
                isAvailable = true
            )
        }

        val request = Request.Builder()
            .url(provider.websocketUrl)
            .addHeader("X-Api-Key", provider.apiKey)
            .addHeader("X-Api-Resource-Id", provider.resourceId)
            .addHeader("X-Api-Request-Id", Uuid.random().toString())
            .addHeader("X-Api-Sequence", "-1")
            .build()

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch {
                    if (this@VolcengineASRController.webSocket !== webSocket) return@launch
                    val payload = buildFullClientRequestPayload()
                    val compressed = gzipCompress(payload)
                    val frame = buildFrame(
                        messageType = MSG_FULL_CLIENT_REQUEST,
                        flags = 0x00,
                        serialization = SER_JSON,
                        compression = COMP_GZIP,
                        payload = compressed
                    )
                    webSocket.send(frame.toByteString())
                    _state.update { it.copy(status = ASRStatus.Listening, errorMessage = null) }
                    startRecorder(webSocket)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                scope.launch {
                    if (this@VolcengineASRController.webSocket !== webSocket) return@launch
                    handleBinaryResponse(bytes.toByteArray())
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                scope.launch {
                    if (this@VolcengineASRController.webSocket !== webSocket) return@launch
                    val causeTypes = generateSequence(t as Throwable?) { it.cause }
                        .take(6)
                        .joinToString(">") { it::class.simpleName ?: "Throwable" }
                    Log.e(TAG, "Volcengine ASR websocket failed http_status=${response?.code ?: "none"} cause_types=$causeTypes")
                    releaseRecorder()
                    setError(realtimeAsrErrorMessage("Volcengine ASR", response?.code, providerCode = response.asrHandshakeErrorCode(), transportError = t))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scope.launch {
                    if (this@VolcengineASRController.webSocket !== webSocket) return@launch
                    val previousStatus = _state.value.status
                    this@VolcengineASRController.webSocket = null
                    releaseRecorder()
                    when {
                        previousStatus == ASRStatus.Error -> Unit
                        isExpectedAsrWebSocketClosure(previousStatus == ASRStatus.Stopping, code) ->
                            _state.update { it.copy(status = ASRStatus.Idle, errorMessage = null) }
                        else -> {
                            Log.w(TAG, "Volcengine ASR websocket closed code=$code")
                            setError(realtimeAsrWebSocketClosedMessage("Volcengine ASR", code))
                        }
                    }
                }
            }
        })
    }

    override fun stop() {
        recorderJob?.cancel()
        releaseRecorder()
        val socket = webSocket
        if (socket != null) {
            _state.update { it.copy(status = ASRStatus.Stopping) }
            val lastFrame = buildFrame(
                messageType = MSG_AUDIO_ONLY,
                flags = FLAG_LAST_PACKET,
                serialization = SER_NONE,
                compression = COMP_NONE,
                payload = ByteArray(0)
            )
            socket.send(lastFrame.toByteString())
            scope.launch {
                delay(1000)
                socket.close(1000, "stop")
                if (webSocket === socket) {
                    webSocket = null
                    _state.update { it.copy(status = ASRStatus.Idle) }
                }
            }
        } else {
            _state.update { it.copy(status = ASRStatus.Idle) }
        }
    }

    override fun dispose() {
        onUtterance = null
        onTranscriptChange = null
        val socket = webSocket
        webSocket = null
        recorderJob?.cancel()
        releaseRecorder()
        socket?.cancel()
        scope.cancel()
    }

    internal fun buildFullClientRequestPayload(): ByteArray {
        val audio = JSONObject()
            .put("format", "pcm")
            .put("rate", SAMPLE_RATE)
            .put("bits", 16)
            .put("channel", 1)
        if (provider.language.isNotBlank()) {
            audio.put("language", provider.language)
        }

        val json = JSONObject()
            .put("user", JSONObject().put("uid", "rikkahub"))
            .put("audio", audio)
            .put(
                "request", JSONObject()
                    .put("model_name", "bigmodel")
                    .put("enable_itn", true)
                    .put("enable_punc", true)
                    .put("show_utterances", true)
                    .put("result_type", "full")
            )
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    private fun handleBinaryResponse(data: ByteArray) {
        if (data.size < 4) {
            Log.w(TAG, "Invalid response frame header")
            setError(realtimeAsrErrorMessage("Volcengine ASR", responseParsingFailed = true))
            return
        }

        val byte1 = data[1].toInt() and 0xFF
        val byte2 = data[2].toInt() and 0xFF
        val messageType = (byte1 shr 4) and 0x0F
        val messageFlags = byte1 and 0x0F
        val compression = byte2 and 0x0F

        var offset = 4

        when (messageType) {
            0x09 -> {
                val hasSequence = (messageFlags and 0x01) != 0
                if (hasSequence) {
                    if (offset + 4 > data.size) {
                        setError(realtimeAsrErrorMessage("Volcengine ASR", responseParsingFailed = true))
                        return
                    }
                    offset += 4
                }

                if (offset + 4 > data.size) {
                    setError(realtimeAsrErrorMessage("Volcengine ASR", responseParsingFailed = true))
                    return
                }
                val payloadSize = ByteBuffer.wrap(data, offset, 4)
                    .order(ByteOrder.BIG_ENDIAN).int
                offset += 4

                if (payloadSize <= 0 || !framePayloadFits(data.size, offset, payloadSize)) {
                    setError(realtimeAsrErrorMessage("Volcengine ASR", responseParsingFailed = true))
                    return
                }

                var payload = data.copyOfRange(offset, offset + payloadSize)
                if (compression == COMP_GZIP) {
                    payload = runCatching { gzipDecompress(payload) }.getOrElse {
                        Log.w(TAG, "Gzip decompression failed cause=${it::class.simpleName}")
                        setError(realtimeAsrErrorMessage("Volcengine ASR", responseParsingFailed = true))
                        return
                    }
                }

                val json = runCatching {
                    JSONObject(String(payload, Charsets.UTF_8))
                }.getOrElse {
                    Log.w(TAG, "Failed to parse response JSON cause=${it::class.simpleName}")
                    setError(realtimeAsrErrorMessage("Volcengine ASR", responseParsingFailed = true))
                    return
                }

                val result = json.optJSONObject("result")
                val utterances = result?.optJSONArray("utterances")
                if (utterances != null) {
                    for (index in 0 until utterances.length()) {
                        val utterance = utterances.optJSONObject(index) ?: continue
                        val id = utterance.optLong("start_time").toString()
                        onUtterance?.invoke(ASRUtterance(id, utterance.optString("text"), utterance.optBoolean("definite")))
                    }
                }
                val text = result?.optString("text", "") ?: ""
                if (text.isNotEmpty() && text != lastText) {
                    lastText = text
                    _state.update { it.copy(transcript = text, errorMessage = null) }
                    onTranscriptChange?.invoke(text)
                }
            }

            0x0F -> {
                if (offset + 4 > data.size) {
                    setError(realtimeAsrErrorMessage("Volcengine ASR", responseParsingFailed = true))
                    return
                }
                val errorCode = ByteBuffer.wrap(data, offset, 4)
                    .order(ByteOrder.BIG_ENDIAN).int
                offset += 4

                if (offset + 4 > data.size) {
                    setError(realtimeAsrErrorMessage("Volcengine ASR", responseParsingFailed = true))
                    return
                }
                val msgSize = ByteBuffer.wrap(data, offset, 4)
                    .order(ByteOrder.BIG_ENDIAN).int
                offset += 4

                if (!framePayloadFits(data.size, offset, msgSize)) {
                    setError(realtimeAsrErrorMessage("Volcengine ASR", responseParsingFailed = true))
                    return
                }
                Log.e(TAG, "Volcengine ASR service reported error code=$errorCode")
                setError("Volcengine ASR 服务报告识别失败（错误码 $errorCode），具体原因无法确认。")
            }

            else -> Log.v(TAG, "Ignored message type: $messageType")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRecorder(socket: WebSocket) {
        recorderJob?.cancel()
        recorderJob = scope.launch(Dispatchers.IO) {
            val minBufferSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val chunkSize = (SAMPLE_RATE * 2 * 200 / 1000).coerceAtLeast(minBufferSize)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                chunkSize * 2
            )
            audioRecord = recorder
            val echoCanceler = me.rerere.asr.enableAcousticEchoCancellation(recorder.audioSessionId)

            try {
                recorder.startRecording()
                val buffer = ByteArray(chunkSize)
                while (isActive) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        val amplitude = calculateRmsAmplitude(buffer, read)
                        _state.update { it.copy(amplitudes = it.amplitudes.appendAmplitude(amplitude)) }
                        if (socket.queueSize() < MAX_WEBSOCKET_QUEUE_BYTES) {
                            val frame = buildFrame(
                                messageType = MSG_AUDIO_ONLY,
                                flags = 0x00,
                                serialization = SER_NONE,
                                compression = COMP_NONE,
                                payload = buffer.copyOfRange(0, read)
                            )
                            socket.send(frame.toByteString())
                        } else {
                            Log.w(TAG, "WebSocket queue full, dropping audio frame")
                        }
                    } else if (read < 0) {
                        throw IllegalStateException("AudioRecord read error: $read")
                    }
                }
            } catch (e: Exception) {
                if (isActive) {
                    Log.e(TAG, "Audio recording failed cause=${e::class.simpleName}")
                    setError("麦克风录音失败，请检查系统麦克风后重试。")
                }
            } finally {
                echoCanceler?.release()
                synchronized(this@VolcengineASRController) {
                    if (audioRecord === recorder) audioRecord = null
                }
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }
    }

    private fun setError(message: String) {
        _state.update { it.copy(status = ASRStatus.Error, errorMessage = message) }
    }

    @Synchronized
    private fun releaseRecorder() {
        recorderJob?.cancel()
        recorderJob = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
    }

    companion object {
        internal const val SAMPLE_RATE = 16000
        internal const val MSG_FULL_CLIENT_REQUEST = 0x01
        internal const val MSG_AUDIO_ONLY = 0x02
        internal const val SER_NONE = 0x00
        internal const val SER_JSON = 0x01
        internal const val COMP_NONE = 0x00
        internal const val COMP_GZIP = 0x01
        internal const val FLAG_LAST_PACKET = 0x02

        internal fun buildFrame(
            messageType: Int,
            flags: Int,
            serialization: Int,
            compression: Int,
            payload: ByteArray
        ): ByteArray {
            val header = byteArrayOf(
                0x11.toByte(),
                ((messageType shl 4) or (flags and 0x0F)).toByte(),
                ((serialization shl 4) or (compression and 0x0F)).toByte(),
                0x00
            )
            val size = ByteBuffer.allocate(4)
                .order(ByteOrder.BIG_ENDIAN)
                .putInt(payload.size)
                .array()
            return header + size + payload
        }

        internal fun gzipCompress(data: ByteArray): ByteArray {
            val bos = ByteArrayOutputStream()
            GZIPOutputStream(bos).use { it.write(data) }
            return bos.toByteArray()
        }

        internal fun gzipDecompress(data: ByteArray): ByteArray {
            return GZIPInputStream(data.inputStream()).use { it.readBytes() }
        }
    }
}
