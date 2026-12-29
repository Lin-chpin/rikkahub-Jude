package me.rerere.rikkahub.personal.heartbeat

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.json.Json

/** One atomic list per assistant; the scheduler still arms only the earliest enabled plan. */
class HeartbeatScheduleStore internal constructor(
    private val preferences: SharedPreferences,
    private val assistantId: String?,
) {
    constructor(context: Context, assistantId: String? = null) : this(
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE), assistantId,
    )

    internal fun planOwners(): Set<String> = synchronized(planLock) {
        planOwnerIds(preferences.all.keys, legacy()?.assistantId)
    }

    private fun legacy() = preferences.getString(PLAN_KEY, null)?.let {
        runCatching { json.decodeFromString<HeartbeatSchedulePlan>(it) }.getOrNull()
    }

    fun list(): List<HeartbeatSchedulePlan> = synchronized(planLock) {
        if (assistantId == null) return emptyList()
        val raw = preferences.getString(planKey(), null)
        if (raw?.trimStart()?.startsWith("[") == true) {
            return runCatching { json.decodeFromString<List<HeartbeatSchedulePlan>>(raw) }.getOrDefault(emptyList())
        }
        val single = if (raw != null) {
            runCatching { json.decodeFromString<HeartbeatSchedulePlan>(raw) }.getOrNull()
        } else {
            legacy()?.takeIf { it.assistantId == assistantId }
        } ?: return emptyList()
        // Persist the assigned ID before exposing it to UI, model or queued alarms.
        val migrated = single.copy(
            assistantId = assistantId,
            id = single.id.ifBlank { kotlin.uuid.Uuid.random().toString() },
        )
        listOf(migrated).also(::write)
    }

    fun observe(): Flow<List<HeartbeatSchedulePlan>> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == planKey() || key == PLAN_KEY) trySend(list())
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        trySend(list())
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().distinctUntilChanged()

    private fun write(plans: List<HeartbeatSchedulePlan>) {
        val editor = preferences.edit()
        if (assistantId != null && legacy()?.assistantId == assistantId) editor.remove(PLAN_KEY)
        if (plans.isEmpty()) editor.remove(planKey())
        else editor.putString(planKey(), json.encodeToString(plans))
        editor.apply()
    }

    fun save(
        plan: HeartbeatSchedulePlan,
        updateId: String? = null,
        expectedPlan: HeartbeatSchedulePlan? = null,
    ): HeartbeatSchedulePlan = synchronized(planLock) {
        require(plan.assistantId == assistantId && !assistantId.isNullOrBlank())
        val plans = list()
        val existing = updateId?.let { id -> requireNotNull(plans.find { it.id == id }) { "Unknown plan id" } }
        // A reminder may have fired while its editor was open. Never restore a consumed occurrence.
        require(expectedPlan == null || expectedPlan == existing) { "Plan changed while editing" }
        val normalized = plan.copy(
            id = existing?.id ?: plan.id.ifBlank { kotlin.uuid.Uuid.random().toString() },
            enabled = existing?.enabled ?: plan.enabled,
            wakeAtMillis = plan.wakeAtMillis.distinct().sorted(),
        )
        require(existing != null || plans.none { it.id == normalized.id }) { "Duplicate plan id" }
        write(if (existing == null) plans + normalized else plans.map { if (it.id == normalized.id) normalized else it })
        normalized
    }

    fun clear(): Unit = synchronized(planLock) {
        requireNotNull(assistantId)
        write(emptyList())
    }

    fun delete(id: String): Boolean = synchronized(planLock) {
        val plans = list()
        if (plans.none { it.id == id }) return false
        write(plans.filterNot { it.id == id })
        true
    }

    internal fun cancel(id: String?, all: Boolean): Boolean = synchronized(planLock) {
        require(!all || id == null) { "Use either id or all" }
        if (id != null) return delete(id)
        val plans = list()
        require(all || plans.size <= 1) { "Provide the plan id, or all=true to cancel every plan" }
        clear()
        plans.isNotEmpty()
    }

    fun setEnabled(id: String, enabled: Boolean, now: Long = System.currentTimeMillis()): Boolean = synchronized(planLock) {
        val plans = list()
        val original = plans.find { it.id == id && it.enabled != enabled } ?: return false
        val current = if (enabled) original.afterWake(now) ?: return false else original
        write(plans.map { if (it.id == id) current.copy(enabled = enabled) else it })
        true
    }

    internal fun refreshCalendar(now: Long): Boolean = synchronized(planLock) {
        val plans = list()
        val updated = plans.map { it.inCurrentTimeZone(now) }
        if (updated == plans) return false
        write(updated)
        true
    }

    fun readForAssistant(assistantId: String?): HeartbeatSchedulePlan? =
        HeartbeatScheduleStore(preferences, assistantId).list()
            .filter { it.enabled && it.wakeAtMillis.isNotEmpty() }
            .minByOrNull { it.wakeAtMillis.min() }

    fun nextWakeAtMillis(assistantId: String? = this.assistantId): Long? =
        readForAssistant(assistantId)?.wakeAtMillis?.minOrNull()

    /** A stale alarm must never consume a replacement plan or a sibling due at the same time. */
    fun consumeDue(
        assistantId: String?,
        nowMillis: Long = System.currentTimeMillis(),
        expectedPlan: HeartbeatSchedulePlan? = null,
    ): Boolean = synchronized(planLock) {
        val store = HeartbeatScheduleStore(preferences, assistantId)
        val plan = store.readForAssistant(assistantId) ?: return false
        if (expectedPlan != null && plan != expectedPlan) return false
        if (plan.wakeAtMillis.none { it <= nowMillis }) return false
        store.write(store.list().mapNotNull { if (it.id == plan.id) it.afterWake(nowMillis) else it })
        true
    }

    companion object {
        private val planLock = Any()
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        private const val PREFERENCES_NAME = "personal_heartbeat_schedule"
        private const val PLAN_KEY = "plan"

        internal fun planOwnerIds(keys: Set<String>, legacyOwner: String?): Set<String> = buildSet {
            legacyOwner?.let { add(it) }
            for (key in keys) {
                if (key.startsWith("${PLAN_KEY}_")) add(key.removePrefix("${PLAN_KEY}_"))
            }
        }.filterTo(mutableSetOf()) { kotlin.uuid.Uuid.parseOrNull(it) != null }
    }

    private fun planKey(): String = assistantId?.let { "${PLAN_KEY}_$it" } ?: PLAN_KEY
}
