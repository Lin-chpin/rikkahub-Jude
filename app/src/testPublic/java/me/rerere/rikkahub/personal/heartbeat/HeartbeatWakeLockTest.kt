package me.rerere.rikkahub.personal.heartbeat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatWakeLockTest {
    private class FakePower {
        val timeouts = mutableListOf<Long>()
        var held = false
        var releases = 0
        val wake = HeartbeatWakeLock(
            acquire = { timeouts += it; held = true },
            held = { held },
            releaseLock = { releases++; held = false },
        )

        fun dispatch(): Long {
            var token = 0L
            wake.acquireForHandoff().dispatch {
                assertTrue(held)
                token = it
                true
            }
            return token
        }
    }

    @Test
    fun handoffCoversStartupAndRunUntilFinally() = runBlocking {
        val power = FakePower()
        val token = power.dispatch()
        val wake = requireNotNull(HeartbeatWakeLock.takeHandoff(token))
        assertSame(power.wake, wake)
        assertNull(HeartbeatWakeLock.takeHandoff(token))
        wake.launch(this) {
            assertTrue(power.held)
            wake.acquireForRun(180_000L)
            assertEquals(listOf(45_000L, 210_000L), power.timeouts)
            assertEquals(0, power.releases)
        }.join()
        assertFalse(power.held)
        assertEquals(1, power.releases)
    }

    @Test
    fun rejectedAndThrowingStartsReleaseTheirOwnHandoffImmediately() {
        val running = FakePower()
        val active = requireNotNull(HeartbeatWakeLock.takeHandoff(running.dispatch()))
        active.acquireForRun(60_000L)
        for (throws in listOf(false, true)) {
            val rejected = FakePower()
            var token = 0L
            val result = runCatching {
                rejected.wake.acquireForHandoff().dispatch {
                    token = it
                    if (throws) throw SecurityException()
                    false
                }
            }
            assertTrue(result.isFailure)
            assertNull(HeartbeatWakeLock.takeHandoff(token))
            assertEquals(1, rejected.releases)
            assertTrue(running.held)
        }
        active.release()
    }

    @Test
    fun cancelledAndDestroyedJobsCannotReleaseOrReacquireAnotherGeneration() = runBlocking {
        val previous = FakePower()
        val oldToken = previous.dispatch()
        val current = FakePower()
        val nextToken = current.dispatch()
        val next = requireNotNull(HeartbeatWakeLock.takeHandoff(nextToken))
        next.acquireForRun(180_000L)
        val old = requireNotNull(HeartbeatWakeLock.takeHandoff(oldToken))
        val started = CompletableDeferred<Unit>()
        val job = old.launch(this) {
            old.acquireForRun(30_000L)
            started.complete(Unit)
            awaitCancellation()
        }
        started.await()
        job.cancelAndJoin()
        old.release()
        old.acquireForRun(60_000L)
        assertEquals(1, previous.releases)
        assertFalse(previous.held)
        assertTrue(current.held)
        next.release()
        next.release()
        assertEquals(1, current.releases)
    }

    @Test
    fun missingPowerPermissionStillAllowsTheRequest() = runBlocking {
        val wake = HeartbeatWakeLock(
            acquire = { throw SecurityException() },
            held = { false },
            releaseLock = { throw AssertionError("unheld lock") },
        )
        var started = false
        var token = 0L
        wake.acquireForHandoff().dispatch {
            token = it
            true
        }
        val received = requireNotNull(HeartbeatWakeLock.takeHandoff(token))
        received.launch(this) {
            received.acquireForRun(60_000L)
            started = true
        }.join()
        assertTrue(started)
    }

    @Test
    fun cancelledBeforeDispatchAlsoReleases() = runBlocking {
        val power = FakePower()
        val wake = requireNotNull(HeartbeatWakeLock.takeHandoff(power.dispatch()))
        wake.launch(CoroutineScope(Job().apply { cancel() })) { error("cancelled job started") }.join()
        assertEquals(1, power.releases)
    }
}
