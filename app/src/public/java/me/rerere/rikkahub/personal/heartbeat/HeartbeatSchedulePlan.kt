package me.rerere.rikkahub.personal.heartbeat

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** A user-visible set of future wake times created by the assistant. */
@Serializable
data class HeartbeatSchedulePlan(
    val assistantId: String? = null,
    val wakeAtMillis: List<Long> = emptyList(),
    val repeatIntervalMinutes: Long? = null,
    val recurrence: String? = null,
    val recurrenceTimeMinutes: Int? = null,
    val createdAtMillis: Long = 0L,
    val id: String = "",
    val label: String = "定时提醒",
    val enabled: Boolean = true,
    val targetScope: String? = null,
    val targetConversationId: String? = null,
)

internal fun HeartbeatSchedulePlan.boundConversationId(): Uuid? =
    if (targetScope == HeartbeatSchedulePlanner.SCOPE_CURRENT_CHAT) {
        targetConversationId?.let { Uuid.parseOrNull(it) }
    } else null

internal fun HeartbeatSchedulePlan.inCurrentTimeZone(now: Long): HeartbeatSchedulePlan {
    if (recurrence == null || recurrenceTimeMinutes == null) return this
    return copy(wakeAtMillis = listOf(HeartbeatSchedulePlanner.nextCalendarWakeAt(recurrence, recurrenceTimeMinutes, now)))
}

internal fun HeartbeatSchedulePlan.afterWake(now: Long): HeartbeatSchedulePlan? {
    val future = wakeAtMillis.filter { it > now }
    if (future.isNotEmpty()) return copy(wakeAtMillis = future)
    val interval = repeatIntervalMinutes
    if (interval != null && interval > 0L) {
        return runCatching {
            copy(wakeAtMillis = listOf(HeartbeatSchedulePlanner.intervalWake(now, interval)))
        }.getOrNull()
    }
    return if (recurrence != null && recurrenceTimeMinutes != null) inCurrentTimeZone(now) else null
}
