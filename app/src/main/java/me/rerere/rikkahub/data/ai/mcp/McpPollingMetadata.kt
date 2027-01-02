package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

// Only successful tool responses reach the inference worker. Never infer an acknowledgement from text.
internal fun McpToolCallResult.endsPollingTurn(toolName: String): Boolean {
    val receipt = meta ?: return false
    if ("endTurn" in receipt) return receipt["endTurn"] == JsonPrimitive(true)
    return toolName == "cinema_post_message" && receipt["open-watch-cinema/endTurn"] == JsonPrimitive(true)
}

internal fun isMcpPollTool(name: String, meta: JsonObject?): Boolean =
    McpPollingMeta(meta).pollTool ?: (name == "open_watch_cinema_tick")

// An explicit generic false must win even if a bridge still sends the old true flag.
internal class McpPollingMeta(private val meta: JsonObject?) {
    private fun value(key: String, legacy: String = key) =
        (meta?.get(key) ?: meta?.get("open-watch-cinema/$legacy")) as? JsonPrimitive
    private fun JsonPrimitive?.label() = this?.contentOrNull?.trim()?.ifEmpty { null }

    val pollTool get() = flag("pollTool")
    val hasMaterial get() = value("hasMaterial", "bridgeHasMaterial")?.booleanOrNull
    val pollIntervalSec get() = value("pollIntervalSec")?.longOrNull
    val minInferenceIntervalSec get() = value("minInferenceIntervalSec")?.longOrNull
    private fun flag(key: String) = value(key)?.takeUnless { it.isString }?.booleanOrNull
    val sessionEnded get() = flag("sessionEnded") == true || flag("roomActive") == false || flag("sessionActive") == false
    val hasUrgentMessage get() = flag("hasUserMessage") == true || flag("urgent") == true ||
        (meta?.get("open-watch-cinema/hasUserDanmaku") == JsonPrimitive(true) && "hasUserMessage" !in meta.orEmpty()) ||
        value("priority")?.takeIf { it.isString }.label().equals("high", ignoreCase = true)

    val urgentTexts: List<String> get() {
        val array = listOf(
            "userMessages",
            "urgentTexts",
            "open-watch-cinema/userDanmaku",
            "open-watch-cinema/userMessages",
        ).firstNotNullOfOrNull { key -> meta?.get(key) as? JsonArray } ?: return emptyList()
        return array.mapNotNull { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
    val sessionId get() = value("sessionId").label()
    val sessionTitle get() = value("sessionTitle").label()
        ?: (meta?.get("open-watch-cinema/movieTitle") as? JsonPrimitive).label()
    val format get() = when {
        meta == null -> null
        meta.keys.any { it in genericKeys } -> "generic"
        meta.keys.any { it.startsWith("open-watch-cinema/") } -> "legacy_cinema"
        else -> null
    }

    private companion object {
        val genericKeys = setOf("pollTool", "hasMaterial", "pollIntervalSec",
            "minInferenceIntervalSec", "sessionId", "sessionTitle", "sessionEnded", "roomActive", "sessionActive",
            "hasUserMessage", "urgent", "priority", "userMessages", "urgentTexts")
    }
}
