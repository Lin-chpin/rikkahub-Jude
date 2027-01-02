package me.rerere.asr

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal interface PcmRecorder {
    fun start()
    fun read(buffer: ByteArray): Int
    fun stop()
    fun release()
}

@SuppressLint("MissingPermission")
private class AndroidPcmRecorder(rate: Int, frameBytes: Int) : PcmRecorder {
    private val channel = AudioFormat.CHANNEL_IN_MONO
    private val format = AudioFormat.ENCODING_PCM_16BIT
    private val recorder = AudioRecord(
        MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, channel, format,
        2 * maxOf(frameBytes, 3200, AudioRecord.getMinBufferSize(rate, channel, format)),
    )
    private var echoCanceler: AcousticEchoCanceler? = null

    override fun start() {
        check(recorder.state == AudioRecord.STATE_INITIALIZED)
        echoCanceler = enableAcousticEchoCancellation(recorder.audioSessionId)
        recorder.startRecording()
        check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
    }

    override fun read(buffer: ByteArray) = recorder.read(buffer, 0, buffer.size)
    override fun stop() = recorder.stop()
    override fun release() {
        try {
            echoCanceler?.release()
        } finally {
            recorder.release()
        }
    }
}

internal class MicrophoneSession(
    private val scope: CoroutineScope,
    private val create: (Int, Int) -> PcmRecorder = ::AndroidPcmRecorder,
) {
    private val lifetime = Mutex()
    private var job: Job? = null
    private var recording: PcmRecorder? = null

    @Synchronized
    fun start(
        rate: Int,
        frameBytes: Int,
        onError: (Exception) -> Unit,
        onFrame: (ByteArray, Int) -> Unit,
    ) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                lifetime.withLock {
                    ensureActive()
                    val recorder = create(rate, frameBytes)
                    try {
                        synchronized(this@MicrophoneSession) {
                            ensureActive()
                            recorder.start()
                            recording = recorder
                        }
                        val buffer = ByteArray(frameBytes)
                        while (isActive) {
                            val count = recorder.read(buffer)
                            ensureActive()
                            check(count >= 0) { "AudioRecord read error: $count" }
                            if (count > 0) onFrame(buffer, count)
                        }
                    } finally {
                        synchronized(this@MicrophoneSession) { stopRecording() }
                        recorder.release()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                onError(e)
            }
        }
        job?.start()
    }

    // Stop unblocks a native read. Only the reader releases the device, before a restart can open it.
    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        stopRecording()
    }

    private fun stopRecording() {
        val recorder = recording ?: return
        recording = null
        runCatching { recorder.stop() }
    }
}
