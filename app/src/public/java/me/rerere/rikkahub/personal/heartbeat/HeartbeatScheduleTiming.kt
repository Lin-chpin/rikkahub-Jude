package me.rerere.rikkahub.personal.heartbeat

import kotlin.math.roundToInt
import kotlin.random.Random

object HeartbeatScheduleTiming {
    private const val JITTER_FRACTION = 0.08
    private const val MILLIS_PER_MINUTE = 60_000L

    /** Calculates the next regular trigger from the selected interval anchor. */
    fun nextRegularTriggerAtMillis(
        nowMillis: Long,
        delayMinutes: Long,
        anchorAtMillis: Long?,
        preserveAnchor: Boolean,
        minimumLeadMillis: Long = 1_000L,
    ): Long {
        val delayMillis = delayMinutes * MILLIS_PER_MINUTE
        val anchorAt = anchorAtMillis ?: nowMillis
        val earliestAt = nowMillis + if (preserveAnchor) minimumLeadMillis else delayMillis
        return maxOf(earliestAt, anchorAt + delayMillis)
    }

    /** Chooses a pending failure retry before the regular heartbeat when it is due sooner. */
    fun earliestRetryOrRegularTriggerAtMillis(
        nowMillis: Long,
        retryAtMillis: Long?,
        regularTriggerAtMillis: Long,
    ): Long {
        val pendingRetryAt = retryAtMillis?.takeIf { it > nowMillis }
        return pendingRetryAt?.let { minOf(it, regularTriggerAtMillis) }
            ?: regularTriggerAtMillis
    }

    fun jitteredDelayMinutes(
        baseMinutes: Int,
        minimumMinutes: Int,
        maximumMinutes: Int,
        jitterUnit: Double = Random.nextDouble(),
    ): Long {
        if (minimumMinutes >= maximumMinutes) return minimumMinutes.toLong()
        val normalizedJitter = jitterUnit.coerceIn(0.0, 1.0)
        val offset = (normalizedJitter * 2.0 - 1.0) * baseMinutes * JITTER_FRACTION
        return (baseMinutes + offset)
            .roundToInt()
            .coerceIn(minimumMinutes, maximumMinutes)
            .toLong()
    }
}

internal fun HeartbeatConfig.nightIntervalMinutes(cycle: SentinelState, goodNightActive: Boolean): Int? =
    if (enabled && goodNightActive && !cycle.active) 10 else null

// A long autonomous run must not silently consume the regular wake that fell inside it.
internal fun retainedRegularTrigger(existing: Long?, now: Long, preserve: Boolean, autonomousRun: Boolean): Long? =
    existing?.takeIf { preserve && (it > now || autonomousRun) }

internal fun dueAutonomousPlan(plan: HeartbeatSchedulePlan?, regularAt: Long?, now: Long): HeartbeatSchedulePlan? {
    if (regularAt != null && regularAt <= now) return null
    return plan?.takeIf { it.wakeAtMillis.any { wake -> wake <= now } }
}

internal fun recoveryTriggerAt(now: Long, config: HeartbeatConfig): Long =
    now + config.generationTimeoutSeconds * 1_000L

internal fun autonomousTriggerTime(due: Long, now: Long, defer: Boolean, retry: Long?): Long {
    if (due > now || !defer) return maxOf(due, now + 1_000L)
    // Leave the original occurrence in storage until generation can actually start.
    return retry?.takeIf { it > now } ?: (now + HeartbeatRetryPolicy.delayMillis(1, 0.5))
}

internal fun minimumIntervalReached(lastClaim: Long, startedAt: Long, minimumMinutes: Int): Boolean =
    lastClaim <= 0L || startedAt < lastClaim || startedAt - lastClaim >= minimumMinutes * 60_000L
