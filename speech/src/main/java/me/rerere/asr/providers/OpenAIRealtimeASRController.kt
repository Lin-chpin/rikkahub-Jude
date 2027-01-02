package me.rerere.asr.providers

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.asr.MicrophoneSession
import me.rerere.asr.ASRUtterance
import me.rerere.asr.ASRController
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.isExpectedAsrWebSocketClosure
import me.rerere.asr.realtimeAsrErrorMessage
import me.rerere.common.http.extractUpstreamCode
import me.rerere.asr.asrHandshakeErrorCode
import me.rerere.asr.realtimeAsrWebSocketClosedMessage
import me.rerere.asr.appendAmplitude
import me.rerere.asr.calculateRmsAmplitude
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "OpenAIRealtimeASR"
private const val MAX_WEBSOCKET_QUEUE_BYTES = 100_000L

class OpenAIRealtimeASRController(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val provider: ASRProviderSetting.OpenAIRealtime
) : ASRController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(ASRState(isAvailable = true))
    override val state: StateFlow<ASRState> = _state.asStateFlow()

    private var webSocket: WebSocket? = null
    private val microphone = MicrophoneSession(scope)
    private var onTranscriptChange: ((String) -> Unit)? = null
    private var onUtterance: ((ASRUtterance) -> Unit)? = null
    private val completedTranscripts = Collections.synchronizedList(mutableListOf<String>())
    private val partialTranscripts = ConcurrentHashMap<String, String>()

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
        completedTranscripts.clear()
        partialTranscripts.clear()
        _state.update {
            ASRState(
                status = ASRStatus.Connecting,
                isAvailable = true
            )
        }

        val request = Request.Builder()
            .url(provider.websocketEndpoint())
            .addHeader("Authorization", "Bearer ${provider.apiKey}")
            .build()

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch {
                    if (this@OpenAIRealtimeASRController.webSocket !== webSocket) return@launch
                    if (_state.value.status != ASRStatus.Connecting) return@launch
                    if (!webSocket.send(provider.sessionUpdateEvent().toString())) {
                        setError("语音识别连接中断，请重试。")
                        return@launch
                    }
                    _state.update { it.copy(status = ASRStatus.Listening, errorMessage = null) }
                    startRecorder(webSocket)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch {
                    if (this@OpenAIRealtimeASRController.webSocket !== webSocket) return@launch
                    handleServerEvent(text)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                scope.launch {
                    if (this@OpenAIRealtimeASRController.webSocket !== webSocket) return@launch
                    val causeTypes = generateSequence(t as Throwable?) { it.cause }
                        .take(6)
                        .joinToString(">") { it::class.simpleName ?: "Throwable" }
                    Log.e(TAG, "Realtime ASR websocket failed http_status=${response?.code ?: "none"} cause_types=$causeTypes")
                    setError(realtimeAsrErrorMessage("OpenAI Realtime", response?.code, providerCode = response.asrHandshakeErrorCode(), transportError = t))
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, "peer_closed")
                onClosed(webSocket, code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scope.launch {
                    if (this@OpenAIRealtimeASRController.webSocket !== webSocket) return@launch
                    val previousStatus = _state.value.status
                    this@OpenAIRealtimeASRController.webSocket = null
                    microphone.stop()
                    when {
                        previousStatus == ASRStatus.Error -> Unit
                        isExpectedAsrWebSocketClosure(previousStatus == ASRStatus.Stopping, code) ->
                            _state.update { it.copy(status = ASRStatus.Idle, errorMessage = null) }
                        else -> {
                            Log.w(TAG, "Realtime ASR websocket closed code=$code")
                            setError(realtimeAsrWebSocketClosedMessage("OpenAI Realtime", code))
                        }
                    }
                }
            }
        })
    }

    override fun stop() {
        microphone.stop()
        val socket = webSocket
        if (socket != null) {
            _state.update { it.copy(status = ASRStatus.Stopping) }
            scope.launch {
                delay(500)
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
        microphone.stop()
        socket?.cancel()
        scope.cancel()
    }

    private fun startRecorder(socket: WebSocket) {
        if (webSocket !== socket || _state.value.status != ASRStatus.Listening) return
        microphone.start(provider.sampleRate, maxOf(4096, provider.sampleRate / 5), onError = { error ->
            scope.launch {
                if (webSocket !== socket || _state.value.status == ASRStatus.Stopping) return@launch
                Log.e(TAG, "Audio recording failed cause=${error::class.simpleName}")
                setError("麦克风录音失败，请检查系统麦克风后重试。")
            }
        }) { buffer, read ->
            val amplitude = calculateRmsAmplitude(buffer, read)
            _state.update { it.copy(amplitudes = it.amplitudes.appendAmplitude(amplitude)) }
            if (socket.queueSize() < MAX_WEBSOCKET_QUEUE_BYTES) {
                val encoded = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                val event = JSONObject()
                    .put("type", "input_audio_buffer.append")
                    .put("audio", encoded)
                check(socket.send(event.toString())) { "ASR websocket refused audio" }
            } else {
                Log.w(TAG, "WebSocket queue full, dropping audio frame")
            }
        }
    }

    private fun handleServerEvent(text: String) {
        val event = runCatching { JSONObject(text) }.getOrElse {
            Log.w(TAG, "Invalid realtime event JSON cause=${it::class.simpleName}")
            setError(realtimeAsrErrorMessage("OpenAI Realtime", responseParsingFailed = true))
            return
        }

        val type = event.optString("type").takeIf(String::isNotBlank) ?: run {
            Log.w(TAG, "Realtime event missing type")
            extractUpstreamCode(text)?.let { code ->
                setError(realtimeAsrErrorMessage("OpenAI Realtime", providerCode = code, providerReportedFailure = true))
                return
            }
            setError(realtimeAsrErrorMessage("OpenAI Realtime", responseParsingFailed = true))
            return
        }
        when (type) {
            "input_audio_buffer.speech_started" -> {
                val itemId = event.optString("item_id")
                if (itemId.isNotEmpty()) {
                    onUtterance?.invoke(ASRUtterance(itemId, "", false, isSpeechStarted = true))
                }
            }

            "input_audio_buffer.speech_stopped" -> {
                val itemId = event.optString("item_id")
                if (itemId.isNotEmpty()) onUtterance?.invoke(ASRUtterance(itemId, "", false, isSpeechStopped = true))
            }

            "input_audio_buffer.committed" -> {
                val itemId = event.optString("item_id")
                if (itemId.isNotEmpty()) onUtterance?.invoke(ASRUtterance(itemId, "", false))
            }

            "conversation.item.input_audio_transcription.delta" -> {
                val itemId = event.optString("item_id", "default")
                val delta = event.optString("delta")
                if (delta.isNotEmpty()) {
                    partialTranscripts[itemId] = (partialTranscripts[itemId] ?: "") + delta
                    onUtterance?.invoke(ASRUtterance(itemId, partialTranscripts[itemId].orEmpty(), false))
                    publishTranscript()
                }
            }

            "conversation.item.input_audio_transcription.completed" -> {
                val itemId = event.optString("item_id", "default")
                val transcript = event.optString("transcript").trim()
                partialTranscripts.remove(itemId)
                if (transcript.isNotEmpty() && onUtterance == null) {
                    completedTranscripts.add(transcript)
                }
                onUtterance?.invoke(ASRUtterance(itemId, transcript, true))
                publishTranscript()
            }

            "error", "conversation.item.input_audio_transcription.failed" -> {
                val error = event.optJSONObject("error")
                Log.w(TAG, "Realtime ASR server reported error code_present=${!error?.optString("code").isNullOrBlank()}")
                setError(
                    realtimeAsrErrorMessage(
                        "OpenAI Realtime",
                        providerCode = extractUpstreamCode(text) ?: error?.optString("code"),
                        providerReportedFailure = true,
                    ),
                )
            }

            else -> {
                Log.v(TAG, "Ignored unsupported realtime event")
            }
        }
    }

    private fun publishTranscript() {
        val transcript = (completedTranscripts + partialTranscripts.values)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        _state.update { it.copy(transcript = transcript, errorMessage = null) }
        onTranscriptChange?.invoke(transcript)
    }

    private fun setError(message: String) {
        val socket = webSocket
        webSocket = null
        microphone.stop()
        socket?.cancel()
        _state.update {
            it.copy(
                status = ASRStatus.Error,
                errorMessage = message
            )
        }
    }

}

private fun ASRProviderSetting.OpenAIRealtime.websocketEndpoint(): String {
    val endpoint = websocketUrl.trim()
    if (endpoint.contains("intent=transcription")) return endpoint
    if (endpoint.contains("model=")) return endpoint
    val separator = if (endpoint.contains("?")) "&" else "?"
    return "${endpoint.trimEnd('/')}${separator}intent=transcription"
}

private fun ASRProviderSetting.OpenAIRealtime.sessionUpdateEvent(): JSONObject {
    val transcription = JSONObject()
        .put("model", model)
    if (language.isNotBlank()) transcription.put("language", language)
    if (prompt.isNotBlank()) transcription.put("prompt", prompt)

    return JSONObject()
        .put("type", "session.update")
        .put(
            "session",
            JSONObject()
                .put("type", "transcription")
                .put(
                    "audio",
                    JSONObject()
                        .put(
                            "input",
                            JSONObject()
                                .put(
                                    "format",
                                    JSONObject()
                                        .put("type", "audio/pcm")
                                        .put("rate", sampleRate)
                                )
                                .put("transcription", transcription)
                                .put(
                                    "noise_reduction",
                                    JSONObject()
                                        .put("type", "near_field")
                                )
                                .put(
                                    "turn_detection",
                                    JSONObject()
                                        .put("type", "server_vad")
                                        .put("threshold", vadThreshold)
                                        .put("prefix_padding_ms", prefixPaddingMs)
                                        .put("silence_duration_ms", silenceDurationMs)
                                )
                        )
                )
        )
}
