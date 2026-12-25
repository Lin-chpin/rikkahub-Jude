package me.rerere.rikkahub.data.voice

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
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
import me.rerere.rikkahub.data.files.FileFolders
import java.io.File
import java.util.UUID
import kotlin.math.min

data class UserVoiceRecorderState(
    val isRecording: Boolean = false,
    val durationMs: Long = 0L,
    val amplitude: Float = 0f,
)

sealed interface UserVoiceStopResult {
    data class Recorded(val file: File, val durationMs: Long) : UserVoiceStopResult
    data object TooShort : UserVoiceStopResult
    data object Cancelled : UserVoiceStopResult
    data class Error(val message: String) : UserVoiceStopResult
}

/**
 * Lightweight hold-to-talk recorder for chat voice messages (m4a/aac, 16kHz mono, 28kbps).
 */
class UserVoiceRecorder(private val context: Context) {
    companion object {
        private const val TAG = "UserVoiceRecorder"
        const val MIN_DURATION_MS = 600L
        const val MAX_DURATION_MS = 120_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(UserVoiceRecorderState())
    val state: StateFlow<UserVoiceRecorderState> = _state.asStateFlow()

    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startTimeMs: Long = 0L
    private var meterJob: Job? = null
    private var onMaxDurationReached: ((UserVoiceStopResult.Recorded) -> Unit)? = null

    fun start(onAutoStop: (UserVoiceStopResult.Recorded) -> Unit): Result<Unit> = runCatching {
        stopAndDiscard()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            error("无法创建语音目录")
        }
        val target = File(dir, "voice_msg_${UUID.randomUUID()}.m4a")
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioSamplingRate(16_000)
            mr.setAudioChannels(1)
            mr.setAudioEncodingBitRate(28_000)
            mr.setOutputFile(target.absolutePath)
            mr.prepare()
            mr.start()
        } catch (error: Throwable) {
            runCatching { mr.release() }
            target.delete()
            Log.e(TAG, "Failed to start MediaRecorder cause=${error::class.simpleName}")
            throw error
        }
        recorder = mr
        outputFile = target
        startTimeMs = System.currentTimeMillis()
        onMaxDurationReached = onAutoStop
        _state.value = UserVoiceRecorderState(isRecording = true)

        meterJob = scope.launch {
            while (isActive && recorder != null) {
                val elapsed = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
                val amp = runCatching {
                    val max = recorder?.maxAmplitude ?: 0
                    min(1f, max / 12_000f)
                }.getOrDefault(0f)
                _state.update { it.copy(durationMs = elapsed, amplitude = amp) }
                if (elapsed >= MAX_DURATION_MS) {
                    val callback = onMaxDurationReached
                    when (val result = stop(cancel = false)) {
                        is UserVoiceStopResult.Recorded -> callback?.invoke(result)
                        else -> Unit
                    }
                    break
                }
                delay(80L)
            }
        }
    }

    fun stop(cancel: Boolean): UserVoiceStopResult {
        meterJob?.cancel()
        meterJob = null
        onMaxDurationReached = null
        val mr = recorder
        val file = outputFile
        val elapsed = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
        recorder = null
        outputFile = null
        _state.value = UserVoiceRecorderState()
        if (mr == null || file == null) return UserVoiceStopResult.Cancelled

        val stopOk = runCatching { mr.stop() }.isSuccess
        runCatching { mr.release() }

        if (cancel) {
            file.delete()
            return UserVoiceStopResult.Cancelled
        }
        if (!stopOk || !file.exists() || file.length() == 0L) {
            file.delete()
            return UserVoiceStopResult.Error("录音失败，请重试")
        }
        if (elapsed < MIN_DURATION_MS) {
            file.delete()
            return UserVoiceStopResult.TooShort
        }
        return UserVoiceStopResult.Recorded(file, elapsed)
    }

    fun stopAndDiscard() {
        stop(cancel = true)
    }

    fun dispose() {
        stopAndDiscard()
        scope.cancel()
    }
}
