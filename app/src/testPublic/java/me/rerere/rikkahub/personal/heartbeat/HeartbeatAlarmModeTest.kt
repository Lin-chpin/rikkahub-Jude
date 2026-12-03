package me.rerere.rikkahub.personal.heartbeat

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatAlarmModeTest {
    @Test
    fun oldConfigDefaultsToRegularAlarmAndOptInSurvivesNormalization() {
        val serializer = HeartbeatConfig.serializer()
        val config = Json.decodeFromString(serializer, """{"enabled":true,"minIntervalMinutes":45}""")
        assertTrue(config.enabled)
        assertEquals(45, config.minIntervalMinutes)
        assertFalse(config.useAlarmClock)
        val enabled = config.copy(useAlarmClock = true).normalized()
        val restored = Json.decodeFromString(serializer, Json.encodeToString(serializer, enabled))
        assertTrue(restored.useAlarmClock)
    }

    @Test
    fun armUsesAlarmClockOnlyWithOptInAndExactPermission() {
        assertAlarmMode(HeartbeatAlarmMode.ALARM_CLOCK, useAlarmClock = true, exactPermission = true)
        assertAlarmMode(HeartbeatAlarmMode.EXACT, useAlarmClock = false, exactPermission = true)
        assertAlarmMode(HeartbeatAlarmMode.INEXACT, useAlarmClock = true, exactPermission = false)
        assertAlarmMode(HeartbeatAlarmMode.INEXACT, useAlarmClock = false, exactPermission = false)
    }

    @Test
    fun lostPermissionFallsBackToInexactAlarm() {
        val calls = mutableListOf<HeartbeatAlarmMode>()
        val mode = armHeartbeatAlarm(
            useAlarmClock = true,
            canScheduleExactAlarms = true,
            setAlarmClock = {
                calls += HeartbeatAlarmMode.ALARM_CLOCK
                throw SecurityException("Exact alarm permission revoked")
            },
            setExactAlarm = { error("Exact permission has been revoked") },
            setInexactAlarm = { calls += HeartbeatAlarmMode.INEXACT },
        )
        assertEquals(HeartbeatAlarmMode.INEXACT, mode)
        assertEquals(listOf(HeartbeatAlarmMode.ALARM_CLOCK, HeartbeatAlarmMode.INEXACT), calls)
    }

    private fun assertAlarmMode(expected: HeartbeatAlarmMode, useAlarmClock: Boolean, exactPermission: Boolean) {
        val calls = mutableListOf<HeartbeatAlarmMode>()
        assertEquals(
            expected,
            armHeartbeatAlarm(
                useAlarmClock = useAlarmClock,
                canScheduleExactAlarms = exactPermission,
                setAlarmClock = { calls += HeartbeatAlarmMode.ALARM_CLOCK },
                setExactAlarm = { calls += HeartbeatAlarmMode.EXACT },
                setInexactAlarm = { calls += HeartbeatAlarmMode.INEXACT },
            ),
        )
        assertEquals(listOf(expected), calls)
    }
}
