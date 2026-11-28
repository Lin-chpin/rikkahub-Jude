package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.math.pow

private const val PREFERENCES_FILE = "tool_usage_stats"
private const val EVENTS_KEY = "mcp_tool_call_events"
private const val RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000
private const val DECAY_HALF_LIFE_DAYS = 7.0

@Serializable
private data class ToolUsageEvent(
    val toolName: String,
    val calledAtMillis: Long,
)

class ToolUsageStatsStore(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES_FILE, Context.MODE_PRIVATE)
    private val lock = Any()

    private var cachedEvents: List<ToolUsageEvent>? = null

    fun recordCall(toolName: String, nowMillis: Long = System.currentTimeMillis()) {
        if (toolName.isBlank()) return
        synchronized(lock) {
            val retained = loadEvents().filter { it.isRecentAt(nowMillis) }
            val updated = retained + ToolUsageEvent(toolName, nowMillis)
            saveEvents(updated)
        }
    }

    fun decayedScores(nowMillis: Long = System.currentTimeMillis()): Map<String, Double> =
        synchronized(lock) {
            val retained = loadEvents().filter { it.isRecentAt(nowMillis) }
            if (retained.size != loadEvents().size) saveEvents(retained)
            retained.groupingBy { it.toolName }
                .fold(0.0) { score, event ->
                    val ageDays = (nowMillis - event.calledAtMillis).coerceAtLeast(0L) / MILLIS_PER_DAY.toDouble()
                    score + 2.0.pow(-ageDays / DECAY_HALF_LIFE_DAYS)
                }
        }

    private fun loadEvents(): List<ToolUsageEvent> {
        cachedEvents?.let { return it }
        val events = preferences.getString(EVENTS_KEY, null)?.let { raw ->
            runCatching { JsonInstant.decodeFromString<List<ToolUsageEvent>>(raw) }.getOrNull()
        }.orEmpty()
        cachedEvents = events
        return events
    }

    private fun saveEvents(events: List<ToolUsageEvent>) {
        cachedEvents = events
        preferences.edit()
            .putString(EVENTS_KEY, JsonInstant.encodeToString(events))
            .apply()
    }

    private fun ToolUsageEvent.isRecentAt(nowMillis: Long): Boolean =
        calledAtMillis in (nowMillis - RETENTION_MILLIS)..nowMillis

    private companion object {
        const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000
    }
}
