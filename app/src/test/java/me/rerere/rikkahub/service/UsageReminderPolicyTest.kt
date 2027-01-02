package me.rerere.rikkahub.service

import me.rerere.usagetracker.UsageReminderAppState
import me.rerere.usagetracker.UsageReminderConfig
import me.rerere.usagetracker.UsageReminderLock
import me.rerere.usagetracker.UsageReminderRule
import me.rerere.usagetracker.UsageReminderState
import me.rerere.usagetracker.UsageReminderPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageReminderPolicyTest {
    private val lock = UsageReminderLock(120_000L, source = "ai_tool", targetPackageName = "app")

    @Test
    fun pureAiLockRestoresOnlyWhileEnabledAndUnexpired() {
        val config = UsageReminderConfig(lockEnabled = true)
        val state = UsageReminderState(locks = mapOf(lock.storageKey() to lock))
        assertTrue(UsageReminderPolicy.shouldMonitor(config, state, 1L))
        assertFalse(UsageReminderPolicy.shouldMonitor(config.copy(lockEnabled = false), state, 1L))
        assertFalse(UsageReminderPolicy.shouldMonitor(config, state, lock.lockedUntilMillis))
        assertFalse(UsageReminderPolicy.shouldMonitor(config, state.withLocks(mapOf(
            "app" to lock.copy(source = "usage_limit"),
        )), 1L))
        assertTrue(UsageReminderPolicy.shouldMonitor(
            UsageReminderConfig(rules = listOf(UsageReminderRule("other", "Other"))), state, 1L,
        ))
    }

    @Test
    fun screenOffWaitsForTheEarliestExpiryAndRulesAreIndependentOnWake() {
        val locks = listOf(lock, lock.copy(targetPackageName = "other", lockedUntilMillis = 50_000L))
        assertEquals(40_000L, UsageReminderPolicy.nextCheckMillis(false, locks, 10_000L, 5L))
        assertEquals(Long.MAX_VALUE, UsageReminderPolicy.nextCheckMillis(false, emptyList(), 1L, 5L))
        assertEquals(1_000L, UsageReminderPolicy.nextCheckMillis(true, locks, 10_000L, 30_000L))
        assertEquals(500L, UsageReminderPolicy.nextCheckMillis(true, locks, 10_000L, 500L))
        assertEquals(30_000L, UsageReminderPolicy.nextCheckMillis(true, emptyList(), 10_000L, 30_000L))
    }

    @Test
    fun notifiesOncePerForegroundEventAndAutoIgnoresAfterThirdReminder() {
        var state = UsageReminderAppState(lastEventTimeMillis = 100L)
        val thresholdMillis = 60L * 60_000L

        assertFalse(
            UsageReminderPolicy.evaluate(state, thresholdMillis - 1L, thresholdMinutes = 60).shouldNotify
        )

        val first = UsageReminderPolicy.evaluate(state, thresholdMillis, thresholdMinutes = 60)
        assertTrue(first.shouldNotify)
        state = first.state

        assertFalse(
            UsageReminderPolicy.evaluate(state, thresholdMillis + 60_000L, thresholdMinutes = 60).shouldNotify
        )

        repeat(2) { index ->
            val next = UsageReminderPolicy.evaluate(
                state.copy(lastEventTimeMillis = 200L + index),
                thresholdMillis + 120_000L + index,
                thresholdMinutes = 60,
            )
            assertTrue(next.shouldNotify)
            state = next.state
        }

        assertEquals(3, state.reminderCount)
        assertTrue(state.ignored)
        assertFalse(
            UsageReminderPolicy.evaluate(
                state.copy(lastEventTimeMillis = 999L),
                thresholdMillis + 300_000L,
                thresholdMinutes = 60,
            ).shouldNotify
        )
    }

    @Test
    fun resetStartsANewReminderCycle() {
        val ignored = UsageReminderAppState(
            reminderCount = 3,
            ignored = true,
            lastEventTimeMillis = 100L,
            lastReminderUsageMillis = 200L,
            lastReminderEventTimeMillis = 100L,
        )

        val reset = UsageReminderPolicy.reset(ignored)

        assertEquals(0, reset.reminderCount)
        assertFalse(reset.ignored)
        assertEquals(0L, reset.lastEventTimeMillis)
        assertEquals(0L, reset.lastReminderUsageMillis)
        assertEquals(0L, reset.lastReminderEventTimeMillis)
    }
}
