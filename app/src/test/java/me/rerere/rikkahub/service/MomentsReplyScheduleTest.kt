package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test

class MomentsReplyScheduleTest {
    @Test
    fun schedulesFutureWorkAndStartsDueWorkAtTheDeadline() {
        assertEquals(MomentsReplySchedule.Alarm(8_000L), momentsReplySchedule(8_000L, 4_000L, 0L, true))
        assertEquals(MomentsReplySchedule.RunNow, momentsReplySchedule(4_000L, 4_000L, 0L, true))
        assertEquals(MomentsReplySchedule.RunNow, momentsReplySchedule(3_000L, 4_000L, 0L, true))
        assertEquals(MomentsReplySchedule.Alarm(5_000L), momentsReplySchedule(3_000L, 4_000L, 0L, false))
        assertEquals(MomentsReplySchedule.Cancel, momentsReplySchedule(null, 4_000L, 0L, true))
    }

    @Test
    fun foregroundSyncRespectsBusyRetryAndRecalculatesItAfterWallClockChange() {
        val retry = MomentsReplyRetry()
        retry.update(nowElapsed = 1_000L, completedCount = 0, MomentsBackgroundOutcome.DEFERRED_BUSY)
        assertEquals(45_000L, retry.remainingMillis(1_000L))
        assertEquals(
            MomentsReplySchedule.Alarm(5_035_000L),
            momentsReplySchedule(999_000L, 5_000_000L, retry.remainingMillis(11_000L), true),
        )
        assertEquals(
            MomentsReplySchedule.RunNow,
            momentsReplySchedule(999_000L, 5_000_000L, retry.remainingMillis(46_000L), true),
        )
    }

    @Test
    fun failuresBackOffAndAnyCompletedItemResetsTheFailureSequence() {
        val retry = MomentsReplyRetry()
        listOf(120_000L, 300_000L, 900_000L, 1_800_000L, 1_800_000L).forEach { expected ->
            retry.update(nowElapsed = 100L, completedCount = 0, MomentsBackgroundOutcome.FAILED)
            assertEquals(expected, retry.remainingMillis(100L))
        }
        retry.update(nowElapsed = 100L, completedCount = 1, MomentsBackgroundOutcome.FAILED)
        assertEquals(120_000L, retry.remainingMillis(100L))
        retry.update(nowElapsed = 100L, completedCount = 1, MomentsBackgroundOutcome.COMPLETED)
        assertEquals(0L, retry.remainingMillis(100L))
        retry.update(nowElapsed = 100L, completedCount = 0, MomentsBackgroundOutcome.FAILED)
        retry.clear()
        assertEquals(0L, retry.remainingMillis(100L))
    }

    @Test
    fun manualSuccessResetsModelBackoffAndPreservesBusyDelay() {
        val retry = MomentsReplyRetry()
        retry.update(100L, 0, MomentsBackgroundOutcome.FAILED)
        retry.recordManualSuccess()
        assertEquals(0L, retry.remainingMillis(100L))
        retry.update(100L, 0, MomentsBackgroundOutcome.FAILED)
        assertEquals(120_000L, retry.remainingMillis(100L))
        retry.update(100L, 0, MomentsBackgroundOutcome.DEFERRED_BUSY)
        retry.recordManualSuccess()
        assertEquals(MOMENTS_BUSY_RETRY_MILLIS, retry.remainingMillis(100L))
    }
}
