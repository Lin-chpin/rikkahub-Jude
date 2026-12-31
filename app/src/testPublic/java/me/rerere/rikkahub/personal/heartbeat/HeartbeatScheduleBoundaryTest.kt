package me.rerere.rikkahub.personal.heartbeat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.uuid.Uuid

class HeartbeatScheduleBoundaryTest {
    private val chat = Uuid.random()
    private val now = LocalDateTime.parse("2026-12-29T12:00").atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val planner = HeartbeatSchedulePlanner()

    @Test fun onceUsesFirstWakeIncludingTheTwoHourBoundary() {
        val request = HeartbeatScheduleRequest("interval", intervalMinutes = 120, count = 2)
        val batch = planner.create(request, "a", now, chat)
        assertEquals("current_chat", batch.targetScope)
        assertEquals(chat.toString(), batch.targetConversationId)
        assertEquals(chat, batch.afterWake(batch.wakeAtMillis.first())?.boundConversationId())

        val later = HeartbeatScheduleRequest("at", at = Instant.ofEpochMilli(now + 7_200_001L).toString())
        val detached = planner.create(later, "a", now, chat)
        assertEquals("latest_chat", detached.targetScope)
        assertNull(detached.targetConversationId)
        assertEquals("latest_chat", planner.create(request, "a", now).targetScope)
        assertEquals(chat, planner.create(later.copy(scope = "current_chat"), "a", now, chat).boundConversationId())
        val window = HeartbeatScheduleRequest(
            "random_window",
            windowStart = Instant.ofEpochMilli(now).toString(),
            windowEnd = Instant.ofEpochMilli(now + 60_000L).toString(),
            count = 2,
        )
        assertEquals(chat, planner.create(window, "a", now, chat).boundConversationId())
    }

    @Test fun recurringDefaultsToLatestUnlessExplicitlyBound() {
        val interval = HeartbeatScheduleRequest("interval", intervalMinutes = 10)
        val recurring = interval.copy(triggerType = "recurring")
        val calendar = HeartbeatScheduleRequest("calendar", triggerType = "recurring", recurrence = "daily", time = "12:05")
        for (request in listOf(interval.copy(repeat = true), recurring, calendar, interval.copy(scope = "latest_chat"))) {
            val plan = planner.create(request, "a", now, chat)
            assertEquals("latest_chat", plan.targetScope)
            assertNull(plan.targetConversationId)
        }
        val bound = planner.create(recurring.copy(scope = "current_chat"), "a", now, chat)
        assertEquals(chat, bound.afterWake(bound.wakeAtMillis.first())?.boundConversationId())
        assertThrows(IllegalArgumentException::class.java) {
            planner.create(interval.copy(scope = "current_chat"), "a", now)
        }
        assertThrows(IllegalArgumentException::class.java) {
            planner.create(interval.copy(scope = "other_chat"), "a", now, chat)
        }
    }

    @Test fun legacyPlansFollowTheAssistantAndToolOutputOmitsChatIds() {
        val legacy = Json.decodeFromString<HeartbeatSchedulePlan>("""{"assistantId":"a","wakeAtMillis":[123]}""")
        assertNull(legacy.targetScope)
        assertNull(legacy.targetConversationId)
        assertEquals("latest_chat", legacy.scheduleToolPayload()["scope"]?.jsonPrimitive?.content)

        val plan = planner.create(HeartbeatScheduleRequest("interval", intervalMinutes = 1), "a", now, chat)
        val restored = Json.decodeFromString<HeartbeatSchedulePlan>(Json.encodeToString(plan))
        assertEquals(plan, restored)
        val payload = restored.scheduleToolPayload()
        assertEquals("current_chat", payload["scope"]?.jsonPrimitive?.content)
        assertFalse(payload.toString().contains(chat.toString()))
    }

    @Test fun editRecomputesFromRemainingWakesAndOnlyReusesAnExistingBinding() {
        val request = HeartbeatScheduleRequest("interval", intervalMinutes = 30, count = 2)
        val plan = planner.create(request, "a", now, chat)
        assertEquals(plan.copy(label = "new"), plan.edited("new", ScheduleRule.ONCE, plan.valueFor(ScheduleRule.ONCE), now))
        val revised = plan.edited("new", ScheduleRule.ONCE, "2026-12-29 16:00", now)
        assertEquals(listOf(now + 3_600_000L, now + 14_400_000L), revised.wakeAtMillis.sorted())
        assertEquals(chat, revised.boundConversationId())

        val single = plan.copy(wakeAtMillis = plan.wakeAtMillis.take(1))
        val later = single.edited("new", ScheduleRule.ONCE, "2026-12-29 14:01", now)
        assertEquals("latest_chat", later.targetScope)
        assertNull(later.targetConversationId)
        val recurring = plan.edited("new", ScheduleRule.INTERVAL, "10", now)
        assertEquals("latest_chat", recurring.targetScope)
        assertNull(recurring.targetConversationId)
        val movedBack = recurring.edited("new", ScheduleRule.ONCE, "2026-12-29 12:10", now)
        assertEquals("latest_chat", movedBack.targetScope)
        assertNull(movedBack.targetConversationId)
        val stale = recurring.copy(targetConversationId = chat.toString())
        assertNull(stale.edited("new", ScheduleRule.ONCE, "2026-12-29 12:10", now).targetConversationId)
    }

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
        val request = HeartbeatScheduleRequest("interval", intervalMinutes = 2, count = 2)
        val plan = planner.create(request, "a", 1L)
        assertEquals(listOf(120001L, 240001L), plan.wakeAtMillis)
        assertSame(plan, plan.inCurrentTimeZone(2L))
        assertThrows(IllegalArgumentException::class.java) { planner.create(request.copy(count = Int.MAX_VALUE), "a") }
        assertThrows(IllegalArgumentException::class.java) { planner.create(request.copy(intervalMinutes = Long.MAX_VALUE), "a") }
        val calendar = plan.copy(recurrence = "daily", recurrenceTimeMinutes = 540)
        val time = Instant.ofEpochMilli(calendar.inCurrentTimeZone(2L).wakeAtMillis.single())
            .atZone(ZoneId.systemDefault()).toLocalTime()
        assertEquals(java.time.LocalTime.of(9, 0), time)
    }
}
