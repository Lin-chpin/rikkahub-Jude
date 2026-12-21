package me.rerere.rikkahub.personal.heartbeat

import java.time.Instant
import java.time.ZoneOffset
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatGoodNightStateTest {
    private val start = Instant.parse("2026-10-01T22:00:00Z").toEpochMilli()

    @Test fun threeConfirmedSilentRunsExitWithoutReplayingTheOriginalGoodNight() {
        var state = HeartbeatGoodNightState(active = true)
        var since = start
        repeat(3) { index ->
            val now = since + 600_000
            state = state.afterHeartbeat(listOf(usage(now, start)), since, now)
            if (index < 2) {
                assertEquals(index + 1, state.noUsageRuns)
                assertEquals(now, state.checkedAtMillis)
            }
            since = now
        }
        assertFalse(state.active)
        assertEquals(0, state.noUsageRuns)
        assertEquals(state, state.afterHeartbeat(listOf(UIMessage.user("晚安")), since, since + 1))
    }

    @Test fun missedFailedStaleAndIncompleteChecksDoNotCountAsInactivity() {
        val state = HeartbeatGoodNightState(true, 2)
        val now = start + 600_000
        for (messages in listOf(
            emptyList(),
            listOf(tool("get_device_usage_stats", """{"error":"permission"}""")),
            listOf(usage(start, start)),
            listOf(usage(now, start, "yesterday")),
            listOf(tool("get_device_usage_stats", "not JSON")),
        )) assertEquals(state, state.afterHeartbeat(messages, start, now))
    }

    @Test fun activityResetsTheCounterEvenWhenNoLockIsAvailable() {
        val state = HeartbeatGoodNightState(true, 2)
        val now = start + 600_000
        val usage = usage(now, now - 1)
        val observed = HeartbeatGoodNightState(true, 0, now)
        assertEquals(observed, state.afterHeartbeat(listOf(usage), start, now))
        assertEquals(observed, state.afterHeartbeat(listOf(usage, lock(true)), start, now))
        assertEquals(HeartbeatGoodNightState(true), state.afterHeartbeat(listOf(usage, lock(false)), start, now))
        assertEquals(HeartbeatGoodNightState(true), state.afterHeartbeat(listOf(lock(true)), start, now))
    }

    @Test fun greetingNeedsIntentAndExpiresAtLocalMorning() {
        assertTrue(isGoodNightGreeting("晚安啦～"))
        assertTrue(isGoodNightGreeting("我先睡了，晚安！"))
        assertFalse(isGoodNightGreeting("不要进入晚安模式"))
        assertFalse(isGoodNightGreeting("你说的晚安是什么意思"))
        assertFalse(isGoodNightGreeting("别说 晚安"))
        val morning = Instant.parse("2026-10-02T08:00:00Z").toEpochMilli()
        for (sent in listOf(start, start + 4 * 3_600_000)) {
            assertTrue(goodNightWindowActive(sent, morning - 1, ZoneOffset.UTC))
            assertFalse(goodNightWindowActive(sent, morning, ZoneOffset.UTC))
        }
    }

    private fun usage(now: Long, latest: Long, period: String = "last_7_days") = tool(
        "get_device_usage_stats",
        """{"query_started_at_ms":$now,"latest_usage_ms":$latest,"period":"$period"}""",
    )

    private fun lock(success: Boolean) = tool(
        "usage_lock_control", """{"success":$success}""", """{"action":"lock"}""",
    )

    private fun tool(name: String, result: String, input: String = "{}") = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool(
            toolCallId = name, toolName = name, input = input,
            output = listOf(UIMessagePart.Text(result)),
        )),
    )
}
