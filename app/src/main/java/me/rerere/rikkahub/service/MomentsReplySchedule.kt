package me.rerere.rikkahub.service

internal const val MOMENTS_BUSY_RETRY_MILLIS = 45_000L
internal const val MOMENTS_FIRST_FAILURE_RETRY_MILLIS = 120_000L

internal sealed interface MomentsReplySchedule {
    data object Cancel : MomentsReplySchedule
    data object RunNow : MomentsReplySchedule
    data class Alarm(val triggerAt: Long) : MomentsReplySchedule
}

internal fun momentsReplySchedule(
    dueAt: Long?,
    now: Long,
    retryRemainingMillis: Long,
    allowImmediate: Boolean,
): MomentsReplySchedule {
    if (dueAt == null) return MomentsReplySchedule.Cancel
    if (dueAt <= now && retryRemainingMillis <= 0 && allowImmediate) {
        return MomentsReplySchedule.RunNow
    }
    // A completed service batch yields to AlarmManager before taking another batch.
    val minimumLeadMillis = 1_000L
    return MomentsReplySchedule.Alarm(maxOf(dueAt, now + maxOf(retryRemainingMillis, minimumLeadMillis)))
}

private val failureRetryDelays = listOf(MOMENTS_FIRST_FAILURE_RETRY_MILLIS, 300_000L, 900_000L, 1_800_000L)

internal class MomentsReplyRetry {
    private var failures = 0
    private var retryAtElapsed = 0L
    private var lastOutcome: MomentsBackgroundOutcome? = null

    fun update(nowElapsed: Long, completedCount: Int, outcome: MomentsBackgroundOutcome) {
        if (completedCount > 0) failures = 0
        val delay = when (outcome) {
            MomentsBackgroundOutcome.COMPLETED -> 0L
            MomentsBackgroundOutcome.DEFERRED_BUSY -> MOMENTS_BUSY_RETRY_MILLIS
            MomentsBackgroundOutcome.FAILED -> {
                failures = (failures + 1).coerceAtMost(failureRetryDelays.size)
                failureRetryDelays[failures - 1]
            }
        }
        retryAtElapsed = nowElapsed + delay
        lastOutcome = outcome
    }

    fun remainingMillis(nowElapsed: Long): Long = (retryAtElapsed - nowElapsed).coerceAtLeast(0)

    fun recordManualSuccess() {
        failures = 0
        if (lastOutcome == MomentsBackgroundOutcome.FAILED) retryAtElapsed = 0
    }

    fun clear() {
        failures = 0
        retryAtElapsed = 0
        lastOutcome = null
    }
}
