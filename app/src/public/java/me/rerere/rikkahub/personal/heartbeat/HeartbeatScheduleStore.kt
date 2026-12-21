package me.rerere.rikkahub.personal.heartbeat

import android.content.Context
import kotlinx.serialization.json.Json

/** Persists autonomous wake plans separately from the normal heartbeat settings. */
class HeartbeatScheduleStore(
    context: Context,
    private val assistantId: String? = null,
) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    internal fun planOwners(): Set<String> = planOwnerIds(preferences.all.keys, readForAssistant(null)?.assistantId)

    fun read(): HeartbeatSchedulePlan? {
        val raw = preferences.getString(planKey(), null)
            ?: if (assistantId != null) {
                preferences.getString(PLAN_KEY, null)?.takeIf { legacy ->
                    runCatching {
                        json.decodeFromString<HeartbeatSchedulePlan>(legacy).assistantId == assistantId
                    }.getOrDefault(false)
                }
            } else {
                null
            }
            ?: return null
        return runCatching {
            json.decodeFromString<HeartbeatSchedulePlan>(raw)
        }.getOrNull()
    }

    fun replace(plan: HeartbeatSchedulePlan): Unit = synchronized(planLock) {
        val normalized = plan.copy(wakeAtMillis = plan.wakeAtMillis.distinct().sorted())
        editPlan(plan.assistantId, normalized)
    }

    fun clear(): Unit = synchronized(planLock) {
        editPlan(assistantId, null)
    }

    private fun editPlan(id: String?, plan: HeartbeatSchedulePlan?) {
        val legacy = preferences.getString(PLAN_KEY, null)?.let {
            runCatching { json.decodeFromString<HeartbeatSchedulePlan>(it) }.getOrNull()
        }
        val editor = preferences.edit()
        if (id != null && legacy?.assistantId == id) editor.remove(PLAN_KEY)
        if (plan == null) editor.remove(planKey(id))
        else editor.putString(planKey(id), json.encodeToString(plan))
        editor.apply()
    }

    internal fun refreshCalendar(now: Long): Boolean = synchronized(planLock) {
        val plan = read() ?: return false
        val updated = plan.inCurrentTimeZone(now)
        if (updated == plan) return false
        replace(updated)
        true
    }

    fun readForAssistant(assistantId: String?): HeartbeatSchedulePlan? =
        HeartbeatScheduleStore(appContext, assistantId).read()

    fun nextWakeAtMillis(assistantId: String? = null): Long? = readForAssistant(assistantId)
        ?.wakeAtMillis
        ?.minOrNull()

    /** Consumes due entries and advances a repeating interval or calendar plan. */
    fun consumeDue(
        assistantId: String?,
        nowMillis: Long = System.currentTimeMillis(),
        expectedPlan: HeartbeatSchedulePlan? = null,
    ): Boolean = synchronized(planLock) {
        val plan = readForAssistant(assistantId) ?: return false
        if (expectedPlan != null && expectedPlan != plan) return false
        if (plan.wakeAtMillis.none { it <= nowMillis }) return false

        val futureWakeTimes = plan.wakeAtMillis.filter { it > nowMillis }
        val nextWakeTimes = if (futureWakeTimes.isNotEmpty()) {
            futureWakeTimes
        } else {
            when {
                plan.repeatIntervalMinutes != null && plan.repeatIntervalMinutes > 0L -> {
                    runCatching {
                        listOf(HeartbeatSchedulePlanner.intervalWake(nowMillis, plan.repeatIntervalMinutes))
                    }.getOrDefault(emptyList())
                }
                plan.recurrence != null && plan.recurrenceTimeMinutes != null -> {
                    listOf(
                        HeartbeatSchedulePlanner.nextCalendarWakeAt(
                            recurrence = plan.recurrence,
                            timeMinutes = plan.recurrenceTimeMinutes,
                            nowMillis = nowMillis,
                        )
                    )
                }
                else -> emptyList()
            }
        }
        if (nextWakeTimes.isEmpty()) {
            HeartbeatScheduleStore(appContext, assistantId).clear()
        } else {
            HeartbeatScheduleStore(appContext, assistantId)
                .replace(plan.copy(wakeAtMillis = nextWakeTimes))
        }
        return true
    }

    companion object {
        private val planLock = Any()
        private const val PREFERENCES_NAME = "personal_heartbeat_schedule"
        private const val PLAN_KEY = "plan"

        internal fun planOwnerIds(keys: Set<String>, legacyOwner: String?): Set<String> = buildSet {
            legacyOwner?.let { add(it) }
            for (key in keys) {
                if (key.startsWith("${PLAN_KEY}_")) add(key.removePrefix("${PLAN_KEY}_"))
            }
        }.filterTo(mutableSetOf()) { kotlin.uuid.Uuid.parseOrNull(it) != null }
    }

    private fun planKey(id: String? = assistantId): String =
        id?.let { "${PLAN_KEY}_$it" } ?: PLAN_KEY
}
