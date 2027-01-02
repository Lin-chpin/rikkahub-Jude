package me.rerere.asr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MicrophoneSessionTest {
    @Test
    fun stopDuringConstructionCannotStartAnOldRecorderOrReleaseItsReplacement() = runBlocking {
        val creating = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val released = CountDownLatch(2)
        val events = CopyOnWriteArrayList<String>()
        val count = AtomicInteger()
        val microphone = MicrophoneSession(this) { _, _ ->
            val id = count.incrementAndGet()
            events.add("create$id")
            if (id == 1) {
                creating.countDown()
                check(proceed.await(5, TimeUnit.SECONDS))
            }
            object : PcmRecorder {
                override fun start() { events.add("start$id") }
                override fun read(buffer: ByteArray): Int {
                    reading.countDown()
                    check(stopped.await(5, TimeUnit.SECONDS))
                    return -1
                }
                override fun stop() {
                    events.add("stop$id")
                    stopped.countDown()
                }
                override fun release() {
                    events.add("release$id")
                    released.countDown()
                }
            }
        }
        fun start() = microphone.start(16000, 64, { throw it }) { _, _ -> error("stale frame") }
        start()
        assertTrue(creating.await(5, TimeUnit.SECONDS))
        microphone.stop()
        start()
        proceed.countDown()
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        microphone.stop()
        microphone.stop()
        assertTrue(released.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("create1", "release1", "create2", "start2", "stop2", "release2"), events)
    }

    @Test
    fun failedStartReleasesDeviceBeforeReportingFailure() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val reported = CountDownLatch(1)
        val microphone = MicrophoneSession(this) { _, _ ->
            object : PcmRecorder {
                override fun start() = error("failed")
                override fun read(buffer: ByteArray) = error("unexpected read")
                override fun stop() = error("unexpected stop")
                override fun release() { events.add("release") }
            }
        }
        microphone.start(16000, 64, {
            events.add("error")
            reported.countDown()
        }) { _, _ -> error("unexpected frame") }
        assertTrue(reported.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("release", "error"), events)
    }
}
