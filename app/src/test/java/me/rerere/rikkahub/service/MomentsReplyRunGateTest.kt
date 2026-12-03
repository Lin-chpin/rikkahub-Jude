package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MomentsReplyRunGateTest {
    @Test
    fun modelAndOcrFailuresRetryButSilentCompletionAndAlreadyHandledRowsDoNot() {
        assertTrue(MomentsProcessOutcome(MomentsProcessIssue.MODEL_UNAVAILABLE).retryableFailure)
        assertTrue(MomentsProcessOutcome(MomentsProcessIssue.OCR_FAILED).retryableFailure)
        assertFalse(MomentsProcessOutcome(MomentsProcessIssue.NO_VISIBLE_COMMENT).retryableFailure)
        assertFalse(MomentsProcessOutcome(MomentsProcessIssue.ALREADY_HANDLED).retryableFailure)
        assertFalse(MomentsProcessOutcome().retryableFailure)
    }

    @Test
    fun activeCallDefersBeforeLoadingOrProcessingWork() = runBlocking {
        val gate = MomentsReplyRunGate { error("Active calls should defer before checking chat jobs") }
        val callId = Uuid.random().toString()
        VoiceCallSessionRegistry.register(callId)
        try {
            val result = gate.tryRunBackground { error("Busy voice call must not run the batch") }
            assertEquals(MomentsBackgroundOutcome.DEFERRED_BUSY, result.outcome)
            assertEquals(0, result.completedCount)
        } finally {
            VoiceCallSessionRegistry.unregister(callId)
        }
    }

    @Test
    fun runningChatJobDefersAndFinishedChatAllowsBackgroundWork() = runBlocking {
        val job = Job()
        val jobs = MutableStateFlow<Map<Uuid, Job?>>(mapOf(Uuid.random() to job))
        val gate = MomentsReplyRunGate { jobs }
        val deferred = gate.tryRunBackground { error("Busy chat must not run the batch") }
        assertEquals(MomentsBackgroundOutcome.DEFERRED_BUSY, deferred.outcome)

        job.complete()
        val completed = gate.tryRunBackground { MomentsBackgroundResult(MomentsBackgroundOutcome.COMPLETED, completedCount = 1) }
        assertEquals(MomentsBackgroundOutcome.COMPLETED, completed.outcome)
        assertEquals(1, completed.completedCount)
    }

    @Test
    fun backgroundAndManualRefreshCannotSelectAndGenerateTheSamePendingItemConcurrently() = runBlocking {
        val jobs = MutableStateFlow<Map<Uuid, Job?>>(emptyMap())
        val gate = MomentsReplyRunGate { jobs }
        val started = CompletableDeferred<Unit>()
        val complete = CompletableDeferred<Unit>()
        var modelCalls = 0
        var pending = true
        val background = async {
            gate.tryRunBackground {
                check(pending)
                modelCalls++
                started.complete(Unit)
                complete.await()
                pending = false
                MomentsBackgroundResult(MomentsBackgroundOutcome.COMPLETED, completedCount = 1)
            }
        }
        started.await()
        assertNull(gate.tryRun { error("Manual refresh cannot select work held by the background batch") })
        complete.complete(Unit)
        assertEquals(1, background.await().completedCount)
        gate.tryRun { if (pending) modelCalls++ }
        assertEquals(1, modelCalls)
    }
}
