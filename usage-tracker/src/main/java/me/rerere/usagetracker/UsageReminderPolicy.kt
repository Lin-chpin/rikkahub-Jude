package me.rerere.usagetracker

data class UsageReminderEvaluation(
    val state: UsageReminderAppState,
    val shouldNotify: Boolean,
)

object UsageReminderPolicy {
    const val AUTO_IGNORE_AFTER_REMINDERS = 3
    const val RULE_INTERVAL_MILLIS = 30_000L

    fun activeLocks(config: UsageReminderConfig, state: UsageReminderState, now: Long): List<UsageReminderLock> =
        if (config.lockEnabled) state.allLocks().values.filter { it.source == "ai_tool" && it.lockedUntilMillis > now }
        else emptyList()

    fun shouldMonitor(config: UsageReminderConfig, state: UsageReminderState, now: Long): Boolean =
        config.rules.any { it.enabled } || activeLocks(config, state, now).isNotEmpty()

    // Screen broadcasts interrupt this wait. Expiry still clears lock notifications while asleep.
    fun nextCheckMillis(
        screenOn: Boolean,
        activeLocks: List<UsageReminderLock>,
        now: Long,
        untilRules: Long?,
    ): Long {
        val expiry = activeLocks.minOfOrNull { it.lockedUntilMillis - now } ?: Long.MAX_VALUE
        if (!screenOn) return expiry
        val lockCheck = if (activeLocks.any { it.targetPackageName != null }) 1_000L else Long.MAX_VALUE
        return minOf(expiry, lockCheck, untilRules ?: Long.MAX_VALUE)
    }

    fun evaluate(
        current: UsageReminderAppState,
        usageMillis: Long,
        thresholdMinutes: Int,
    ): UsageReminderEvaluation {
        val thresholdMillis = thresholdMinutes.coerceAtLeast(0).toLong() * 60_000L
        val shouldNotify = !current.ignored &&
            usageMillis >= thresholdMillis &&
            current.lastEventTimeMillis > current.lastReminderEventTimeMillis

        if (!shouldNotify) {
            return UsageReminderEvaluation(current, shouldNotify = false)
        }

        val reminderCount = current.reminderCount + 1
        return UsageReminderEvaluation(
            state = current.copy(
                reminderCount = reminderCount,
                ignored = reminderCount >= AUTO_IGNORE_AFTER_REMINDERS,
                lastReminderUsageMillis = usageMillis,
                lastReminderEventTimeMillis = current.lastEventTimeMillis,
            ),
            shouldNotify = true,
        )
    }

    fun reset(current: UsageReminderAppState): UsageReminderAppState {
        return current.copy(
            reminderCount = 0,
            ignored = false,
            lastEventTimeMillis = 0L,
            lastReminderUsageMillis = 0L,
            lastReminderEventTimeMillis = 0L,
        )
    }
}
