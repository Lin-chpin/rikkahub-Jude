package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlin.uuid.Uuid

internal class MomentsReplyRunGate(
    private val conversationJobs: () -> Flow<Map<Uuid, Job?>>,
) {
    private val batch = Mutex()

    suspend fun <T : Any> tryRun(block: suspend () -> T): T? {
        // Claim before selecting rows, so a competing batch cannot select stale pending work.
        if (!batch.tryLock()) return null
        return try {
            block()
        } finally {
            batch.unlock()
        }
    }

    suspend fun tryRunBackground(
        block: suspend () -> MomentsBackgroundResult,
    ): MomentsBackgroundResult {
        val deferred = MomentsBackgroundResult(MomentsBackgroundOutcome.DEFERRED_BUSY)
        return tryRun {
            try {
                checkBackgroundAllowed()
                block()
            } catch (_: MomentsBackgroundBusy) {
                deferred
            }
        } ?: deferred
    }

    suspend fun checkBackgroundAllowed() {
        if (VoiceCallSessionRegistry.isActive() ||
            conversationJobs().first().values.any { it?.isActive == true } ||
            VoiceCallSessionRegistry.isActive()
        ) {
            throw MomentsBackgroundBusy()
        }
    }
}

// The OCR fallback must propagate a busy signal instead of treating it as a failed vision request.
internal class MomentsBackgroundBusy : CancellationException()
