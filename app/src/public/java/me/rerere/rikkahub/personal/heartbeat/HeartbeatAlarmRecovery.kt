package me.rerere.rikkahub.personal.heartbeat

private const val SERVICE_QUEUE_TIMEOUT_MILLIS = 30_000L

internal data class HeartbeatAlarmPlan(
    val config: HeartbeatConfig,
    val triggerAt: Long?,
    val activeUntil: Long?,
)

internal fun recoverOverdueHeartbeats(
    plans: List<HeartbeatAlarmPlan>,
    now: Long,
    dispatch: (HeartbeatConfig, Long) -> Boolean,
) {
    if (plans.any { it.activeUntil != null }) return
    val due = plans.mapNotNull { plan ->
        plan.triggerAt?.takeIf { it <= now }?.let { plan.config to it }
    }.sortedBy { (_, triggerAt) ->
        triggerAt
    }
    for ((config, triggerAt) in due) {
        if (dispatch(config, triggerAt)) return
    }
}

internal fun nextHeartbeatAlarm(
    plans: List<HeartbeatAlarmPlan>,
    now: Long,
    minimumLeadMillis: Long,
): Pair<HeartbeatConfig, Long>? {
    val (config, storedTriggerAt) = plans.mapNotNull { plan ->
        plan.triggerAt?.let { plan.config to it }
    }.minByOrNull { (_, triggerAt) -> triggerAt } ?: return null
    // The service rearms after releasing its job. The lease keeps a lost start recoverable.
    val activeUntil = plans.mapNotNull(HeartbeatAlarmPlan::activeUntil).maxOrNull()
    return config to maxOf(storedTriggerAt, activeUntil ?: 0L, now + minimumLeadMillis)
}

internal fun HeartbeatRunStatus.activeUntil(now: Long, runTimeoutMillis: Long): Long? {
    val (since, timeout) = when (phase) {
        HeartbeatRunPhase.QUEUED -> updatedAtMillis to SERVICE_QUEUE_TIMEOUT_MILLIS
        HeartbeatRunPhase.RUNNING -> (startedAtMillis ?: updatedAtMillis) to runTimeoutMillis
        else -> return null
    }
    // A persisted status cannot indefinitely block recovery after process death or a clock change.
    return since?.takeIf { now - it in 0L until timeout }?.plus(timeout)
}

internal fun recoverOverdueHeartbeat(
    triggerAt: Long,
    now: Long,
    status: HeartbeatRunStatus,
    runTimeoutMillis: Long,
    isVoiceCallActive: () -> Boolean,
    onVoiceCallBlocked: () -> Unit,
    dispatch: () -> Boolean,
): Boolean {
    if (triggerAt > now || status.activeUntil(now, runTimeoutMillis) != null) return false
    if (isVoiceCallActive()) {
        onVoiceCallBlocked()
        return false
    }
    return dispatch()
}
