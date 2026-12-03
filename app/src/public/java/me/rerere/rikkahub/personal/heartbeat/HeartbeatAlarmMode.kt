package me.rerere.rikkahub.personal.heartbeat

internal enum class HeartbeatAlarmMode(val logValue: String) {
    ALARM_CLOCK("alarm_clock"),
    EXACT("exact"),
    INEXACT("inexact"),
}

internal fun armHeartbeatAlarm(
    useAlarmClock: Boolean,
    canScheduleExactAlarms: Boolean,
    setAlarmClock: () -> Unit,
    setExactAlarm: () -> Unit,
    setInexactAlarm: () -> Unit,
): HeartbeatAlarmMode {
    if (canScheduleExactAlarms) {
        try {
            if (useAlarmClock) {
                setAlarmClock()
                return HeartbeatAlarmMode.ALARM_CLOCK
            }
            setExactAlarm()
            return HeartbeatAlarmMode.EXACT
        } catch (_: SecurityException) {
            // Permission can change between checking it and registering the alarm.
        }
    }
    setInexactAlarm()
    return HeartbeatAlarmMode.INEXACT
}
