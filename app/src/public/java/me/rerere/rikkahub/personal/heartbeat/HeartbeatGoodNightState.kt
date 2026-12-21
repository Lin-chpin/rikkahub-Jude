package me.rerere.rikkahub.personal.heartbeat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.time.Instant
import java.time.ZoneId

private val greeting = Regex("""(?:^|[\s，。！？、,!.~～]|我睡了|我要睡了|先睡了)晚安[啦呀啊哦噢哟咯哈呢嘛]*(?:$|[\s，。！、,!.~～]|\p{So})""")
private val negation = Regex("""(?:不要|不用|别|取消|退出|关闭|不说|不是|禁用|禁止)[^。！？\n]*晚安|晚安模式""")

internal fun isGoodNightGreeting(text: String) =
    greeting.containsMatchIn(text) && !negation.containsMatchIn(text)

internal fun goodNightWindowActive(start: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
    if (start <= 0L || now < start) return false
    val sent = Instant.ofEpochMilli(start).atZone(zone)
    // A greeting after midnight still belongs to the night ending that morning.
    val morning = sent.toLocalDate().plusDays(if (sent.hour < 8) 0L else 1L)
    return now < morning.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
}

internal data class HeartbeatGoodNightState(
    val active: Boolean,
    val noUsageRuns: Int = 0,
    val checkedAtMillis: Long = 0,
) {
    fun afterHeartbeat(
        currentRunMessages: List<UIMessage>,
        previousCheck: Long,
        runStartedAtMillis: Long,
    ): HeartbeatGoodNightState {
        if (!active || previousCheck <= 0L || previousCheck >= runStartedAtMillis) return this
        val tools = currentRunMessages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>()
        val locks = tools.filter { tool ->
            tool.toolName == "usage_lock_control" &&
                (runCatching { tool.inputAsJson() }.getOrNull() as? JsonObject)?.get("action") == JsonPrimitive("lock")
        }
        val since = Instant.ofEpochMilli(previousCheck).atZone(ZoneId.systemDefault()).toLocalDate()
        val samples = tools.filter { it.toolName == "get_device_usage_stats" }.mapNotNull { tool ->
            val result = tool.resultObject() ?: return@mapNotNull null
            val checked = (result["query_started_at_ms"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val latest = (result["latest_usage_ms"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val today = Instant.ofEpochMilli(checked).atZone(ZoneId.systemDefault()).toLocalDate()
            val period = (result["period"] as? JsonPrimitive)?.content
            if (checked < runStartedAtMillis || latest < 0L ||
                !(period == "last_7_days" || (period == "today" && since == today))
            ) return@mapNotNull null
            checked to latest
        }
        val sample = samples.maxByOrNull { it.first }
        // A failed lock needs another chance. Do not advance past the unhandled activity.
        if (locks.any { (it.resultObject()?.get("success") as? JsonPrimitive)?.booleanOrNull != true }) {
            return copy(noUsageRuns = 0)
        }
        if (locks.isNotEmpty() || samples.any { it.second > previousCheck }) {
            return copy(noUsageRuns = 0, checkedAtMillis = sample?.first ?: 0L)
        }
        // A skipped/failed query is not evidence of inactivity.
        if (sample == null) return this
        val runs = noUsageRuns + 1
        return if (runs >= 3) HeartbeatGoodNightState(active = false)
        else copy(noUsageRuns = runs, checkedAtMillis = sample.first)
    }

    private fun UIMessagePart.Tool.resultObject(): JsonObject? =
        output.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull { part ->
            runCatching { Json.parseToJsonElement(part.text) as? JsonObject }.getOrNull()
        }
}
