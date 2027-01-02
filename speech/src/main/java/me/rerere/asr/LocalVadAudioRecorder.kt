package me.rerere.asr

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

private const val TAG = "LocalVadAudioRecorder"

/**
 * Pure Kotlin energy-based VAD state machine extracted for JVM unit testing.
 */
internal class LocalVadTracker(
    private val sampleRate: Int = 16_000,
    private val startThreshold: Double = 0.032,
    private val continueThreshold: Double = 0.020,
    private val startConfirmMs: Long = 180L,
    private val silenceCutoffMs: Long = 950L,
    private val maxUtteranceMs: Long = 120_000L,
    private val minUtteranceMs: Long = 350L,
    preRollMs: Long = 300L,
) {
    sealed interface Event {
        data object None : Event
        data object SpeechStarted : Event
        data class UtteranceReady(val pcm: ByteArray, val durationMs: Long) : Event
    }

    private val bytesPerMs = (sampleRate * 2) / 1000
    private val maxPreRollBytes = (preRollMs * bytesPerMs).toInt().coerceAtLeast(bytesPerMs * 100)
    private val preRoll = ArrayDeque<ByteArray>()
    private var preRollBytes = 0
    private val utteranceStream = ByteArrayOutputStream()

    var isSpeaking: Boolean = false
        private set
    private var aboveMs: Long = 0L
    private var silenceMs: Long = 0L
    private var speakingMs: Long = 0L

    fun onChunk(chunk: ByteArray, length: Int = chunk.size, thresholdMultiplier: Double = 1.0): Event {
        if (length <= 0) return Event.None
        val data = if (length == chunk.size) chunk else chunk.copyOfRange(0, length)
        val chunkMs = (data.size.toLong() / bytesPerMs.coerceAtLeast(1)).coerceAtLeast(1L)
        val rms = calculateNormalizedRms(data)
        val mult = thresholdMultiplier.coerceAtLeast(1.0)

        if (!isSpeaking) {
            appendPreRoll(data)
            if (rms >= startThreshold * mult) {
                aboveMs += chunkMs
                if (aboveMs >= startConfirmMs) {
                    isSpeaking = true
                    aboveMs = 0L
                    silenceMs = 0L
                    speakingMs = 0L
                    utteranceStream.reset()
                    for (frame in preRoll) {
                        utteranceStream.write(frame)
                    }
                    speakingMs += preRollBytes.toLong() / bytesPerMs.coerceAtLeast(1)
                    preRoll.clear()
                    preRollBytes = 0
                    return Event.SpeechStarted
                }
            } else {
                aboveMs = 0L
            }
            return Event.None
        }

        utteranceStream.write(data)
        speakingMs += chunkMs
        if (rms >= continueThreshold * mult) {
            silenceMs = 0L
        } else {
            silenceMs += chunkMs
        }
        if (silenceMs >= silenceCutoffMs || speakingMs >= maxUtteranceMs) {
            return finishCurrent()
        }
        return Event.None
    }

    fun commitCurrent(): Event.UtteranceReady? {
        if (!isSpeaking) return null
        val event = finishCurrent()
        return event as? Event.UtteranceReady
    }

    fun reset() {
        isSpeaking = false
        aboveMs = 0L
        silenceMs = 0L
        speakingMs = 0L
        utteranceStream.reset()
        preRoll.clear()
        preRollBytes = 0
    }

    private fun finishCurrent(): Event {
        val pcm = utteranceStream.toByteArray()
        val duration = (pcm.size.toLong() / bytesPerMs.coerceAtLeast(1))
        reset()
        return if (duration >= minUtteranceMs && pcm.isNotEmpty()) {
            Event.UtteranceReady(pcm, duration)
        } else {
            Event.None
        }
    }

    private fun appendPreRoll(frame: ByteArray) {
        preRoll.addLast(frame)
        preRollBytes += frame.size
        while (preRollBytes > maxPreRollBytes && preRoll.isNotEmpty()) {
            preRollBytes -= preRoll.removeFirst().size
        }
    }

    companion object {
        fun calculateNormalizedRms(pcm16le: ByteArray): Double {
            val sampleCount = pcm16le.size / 2
            if (sampleCount <= 0) return 0.0
            var sumSq = 0.0
            for (i in 0 until sampleCount) {
                val idx = i * 2
                val sample = ((pcm16le[idx + 1].toInt() shl 8) or (pcm16le[idx].toInt() and 0xFF)).toShort()
                val normalized = sample / 32768.0
                sumSq += normalized * normalized
            }
            return sqrt(sumSq / sampleCount)
        }
    }
}

/**
 * Hands-free local VAD recorder for direct omnimodal voice calls without external ASR.
 * Outputs standard 16kHz mono 16-bit WAV files ready for both Gemini inlineData and OpenAI input_audio.
 */
class LocalVadAudioRecorder(
    private val context: Context,
    private val outputDir: File,
    private val bargeInThresholdMultiplier: Double = 2.6,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val microphone = MicrophoneSession(scope)
    private val resetRequested = AtomicBoolean(false)
    private val commitRequested = AtomicBoolean(false)
    @Volatile
    private var ttsPlaying: Boolean = false
    @Volatile
    private var muted: Boolean = false

    fun setTtsPlaying(playing: Boolean) {
        ttsPlaying = playing
    }

    fun setMuted(muted: Boolean) {
        this.muted = muted
        if (muted) resetRequested.set(true)
    }

    fun commitCurrentUtterance() {
        commitRequested.set(true)
    }

    fun start(
        allowBargeIn: Boolean,
        onSpeechStarted: () -> Unit,
        onAmplitude: (Float) -> Unit,
        onUtterance: (File, Long) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            onError("请先授予麦克风权限。")
            return
        }
        val tracker = LocalVadTracker()
        microphone.start(16_000, 1920, onError = { error ->
            Log.e(TAG, "VAD recording error cause=${error::class.simpleName}")
            onError("语音直听录音中断，请重试。")
        }) frame@{ buffer, read ->
            if (resetRequested.getAndSet(false)) tracker.reset()
            if (commitRequested.compareAndSet(true, false)) {
                tracker.commitCurrent()?.let { ready ->
                    emitUtterance(ready, onUtterance)
                }
                return@frame
            }

            if (muted || (!allowBargeIn && ttsPlaying)) {
                if (tracker.isSpeaking) tracker.reset()
                onAmplitude(0f)
                return@frame
            }

            val amp = calculateRmsAmplitude(buffer, read)
            onAmplitude(amp)
            val mult = if (ttsPlaying) bargeInThresholdMultiplier else 1.0
            when (val event = tracker.onChunk(buffer, read, mult)) {
                LocalVadTracker.Event.None -> Unit
                LocalVadTracker.Event.SpeechStarted -> onSpeechStarted()
                is LocalVadTracker.Event.UtteranceReady -> emitUtterance(event, onUtterance)
            }
        }
    }

    private fun emitUtterance(
        ready: LocalVadTracker.Event.UtteranceReady,
        onUtterance: (File, Long) -> Unit,
    ) {
        if (!outputDir.exists()) outputDir.mkdirs()
        val file = File(outputDir, "voice_call_${UUID.randomUUID()}.wav")
        runCatching {
            file.writeBytes(wrapPcm16MonoAsWav(ready.pcm, sampleRate = 16_000))
        }.onSuccess {
            onUtterance(file, ready.durationMs)
        }.onFailure { error ->
            Log.w(TAG, "Failed to save WAV utterance cause=${error::class.simpleName}")
        }
    }

    fun stop() {
        microphone.stop()
        commitRequested.set(false)
    }

    fun dispose() {
        stop()
        scope.cancel()
    }
}

private fun wrapPcm16MonoAsWav(pcm: ByteArray, sampleRate: Int): ByteArray {
    val channels = 1
    val bitsPerSample = 16
    val byteRate = sampleRate * channels * bitsPerSample / 8
    val blockAlign = channels * bitsPerSample / 8
    val header = ByteArray(44)
    fun putAscii(offset: Int, value: String) {
        for (i in value.indices) header[offset + i] = value[i].code.toByte()
    }
    fun putIntLE(offset: Int, v: Int) {
        header[offset] = (v and 0xFF).toByte()
        header[offset + 1] = ((v shr 8) and 0xFF).toByte()
        header[offset + 2] = ((v shr 16) and 0xFF).toByte()
        header[offset + 3] = ((v shr 24) and 0xFF).toByte()
    }
    fun putShortLE(offset: Int, v: Int) {
        header[offset] = (v and 0xFF).toByte()
        header[offset + 1] = ((v shr 8) and 0xFF).toByte()
    }
    putAscii(0, "RIFF")
    putIntLE(4, pcm.size + 36)
    putAscii(8, "WAVE")
    putAscii(12, "fmt ")
    putIntLE(16, 16)
    putShortLE(20, 1)
    putShortLE(22, channels)
    putIntLE(24, sampleRate)
    putIntLE(28, byteRate)
    putShortLE(32, blockAlign)
    putShortLE(34, bitsPerSample)
    putAscii(36, "data")
    putIntLE(40, pcm.size)
    return header + pcm
}
