package me.rerere.rikkahub.personal.heartbeat

import org.junit.Assert.*
import org.junit.Test

class HeartbeatScheduleBoundaryTest {
    @Test fun nightAlarmAndGateUseTheSameInterval() {
        val config = HeartbeatConfig(enabled = true)
        val minutes = requireNotNull(config.nightIntervalMinutes(SentinelState(), true))
        val trigger = HeartbeatScheduleTiming.nextRegularTriggerAtMillis(1L, minutes.toLong(), 1L, true)
        assertEquals(600001L, trigger)
        assertTrue(minimumIntervalReached(1L, trigger, minutes))
        assertFalse(minimumIntervalReached(1L, trigger, config.minIntervalMinutes))
        assertNull(config.nightIntervalMinutes(SentinelState(active = true), true))
        assertNull(config.nightIntervalMinutes(SentinelState(), false))
    }

    @Test fun deferredPlanAndSingleAssistantRecoveryKeepFutureAlarms() {
        val config = HeartbeatConfig(enabled = true, assistantId = "a")
        val recovery = recoveryTriggerAt(1000L, config)
        assertEquals(181000L, recovery)
        assertEquals(config to recovery, nextHeartbeatAlarm(listOf(HeartbeatAlarmPlan(config, recovery, recovery)), 1000L, 1000L))
        assertEquals(2000L, autonomousTriggerTime(1L, 1000L, true, 2000L))
        assertTrue(autonomousTriggerTime(1L, 1000L, true, null) > 2000L)
    }

    @Test fun anOverlappingRegularWakeRunsBeforeTheNextAutonomousOne() {
        val plan = HeartbeatSchedulePlan(wakeAtMillis = listOf(100L))
        assertSame(plan, dueAutonomousPlan(plan, 200L, 100L))
        assertNull(dueAutonomousPlan(plan.copy(enabled = false), 200L, 100L))
        val regular = retainedRegularTrigger(200L, 300L, preserve = true, autonomousRun = true)
        assertEquals(200L, regular)
        assertNull(dueAutonomousPlan(plan, regular, 300L))
        assertNull(retainedRegularTrigger(200L, 300L, preserve = true, autonomousRun = false))
        assertSame(plan, dueAutonomousPlan(plan, 500L, 310L))
    }

    @Test fun ownersIncludeLegacyAndPlanOnlyAssistants() {
        val a = "00000000-0000-0000-0000-000000000001"
        val b = "00000000-0000-0000-0000-000000000002"
        assertEquals(setOf(a, b), HeartbeatScheduleStore.planOwnerIds(setOf("plan_$a", "plan", "plan_bad"), b))
    }

    @Test fun boundedPlansAndLocalCalendar() {
        val planner = HeartbeatSchedulePlanner()
        val request = HeartbeatScheduleRequest("interval", intervalMinutes = 2, count = 2)
        val plan = planner.create(request, "a", 1L)
        assertEquals(listOf(120001L, 240001L), plan.wakeAtMillis)
        assertSame(plan, plan.inCurrentTimeZone(2L))
        assertThrows(IllegalArgumentException::class.java) { planner.create(request.copy(count = Int.MAX_VALUE), "a") }
        assertThrows(IllegalArgumentException::class.java) { planner.create(request.copy(intervalMinutes = Long.MAX_VALUE), "a") }
        val calendar = plan.copy(recurrence = "daily", recurrenceTimeMinutes = 540)
        val time = java.time.Instant.ofEpochMilli(calendar.inCurrentTimeZone(2L).wakeAtMillis.single())
            .atZone(java.time.ZoneId.systemDefault()).toLocalTime()
        assertEquals(java.time.LocalTime.of(9, 0), time)
    }
}
