package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart

/**
 * 消息 parts 按工具边界分组的结果
 * - Content: 普通内容（Text、Image、Reasoning 等）
 * - Tools: 连续的已执行工具
 */
internal sealed class PartGroup {
    data class Content(val parts: List<UIMessagePart>) : PartGroup()
    data class Tools(val tools: List<UIMessagePart.Tool>) : PartGroup()
}

/**
 * 将消息 parts 按工具边界分组
 *
 * 例如 [Text1, Tool1, Tool2, Text2, Tool3] 会分组为:
 * - Content([Text1])
 * - Tools([Tool1, Tool2])
 * - Content([Text2])
 * - Tools([Tool3])
 *
 * 这样可以确保 tool_use/functionCall 后面紧跟 tool_result/functionResponse
 */
internal fun groupPartsByToolBoundary(parts: List<UIMessagePart>): List<PartGroup> {
    val groups = mutableListOf<PartGroup>()
    val currentContent = mutableListOf<UIMessagePart>()
    val currentTools = mutableListOf<UIMessagePart.Tool>()

    fun flushContent() {
        if (currentContent.isNotEmpty()) {
            groups.add(PartGroup.Content(currentContent.toList()))
            currentContent.clear()
        }
    }

    fun flushTools() {
        if (currentTools.isNotEmpty()) {
            groups.add(PartGroup.Tools(currentTools.toList()))
            currentTools.clear()
        }
    }

    for (part in parts) {
        if (part is UIMessagePart.Tool && part.isExecuted) {
            flushContent()
            currentTools.add(part)
        } else {
            flushTools()
            currentContent.add(part)
        }
    }

    flushContent()
    flushTools()
    return groups
}

/**
 * Combines consecutive `"user"` turns (for example, a trailing `functionResponse`/`tool_result`
 * directly followed by the next user prompt) so providers maintain strict user/assistant alternation.
 */
internal fun mergeAdjacentUserEntries(entries: JsonArray, contentField: String): JsonArray {
    if (entries.size < 2) return entries
    val merged = mutableListOf<JsonElement>()
    for (entry in entries) {
        val current = entry as? JsonObject
        val previous = merged.lastOrNull() as? JsonObject
        val prevContent = previous?.get(contentField) as? JsonArray
        val currContent = current?.get(contentField) as? JsonArray
        val prevIsToolResultOnly = prevContent != null && prevContent.isNotEmpty() && prevContent.all { block ->
            val obj = block as? JsonObject ?: return@all false
            obj.containsKey("functionResponse") || obj["type"]?.jsonPrimitive?.contentOrNull == "tool_result"
        }
        if (
            previous?.get("role")?.jsonPrimitive?.contentOrNull == "user" &&
            current?.get("role")?.jsonPrimitive?.contentOrNull == "user" &&
            prevIsToolResultOnly &&
            currContent != null
        ) {
            merged[merged.lastIndex] = JsonObject(
                previous + (contentField to JsonArray(prevContent + currContent))
            )
        } else {
            merged.add(entry)
        }
    }
    return JsonArray(merged)
}

internal const val NO_USER_REPLY_BOUNDARY = "[system_event: time_passed_no_user_reply]"

internal enum class AssistantTurnProtocol(
    private val historyField: String,
    private val assistantRole: String,
    private val contentField: String,
    private val assistantTextType: String?,
    boundaryTextType: String?,
) {
    GOOGLE("contents", "model", "parts", null, null),
    CLAUDE("messages", "assistant", "content", "text", "text"),
    CHAT_COMPLETIONS("messages", "assistant", "content", "text", null),
    RESPONSES("input", "assistant", "content", "output_text", null);

    // The wire uses a user turn for alternation. The fixed marker represents elapsed time.
    private val boundary = buildJsonObject {
        put("role", "user")
        if (contentField == "parts" || boundaryTextType != null) {
            put(contentField, JsonArray(listOf(buildJsonObject {
                boundaryTextType?.let { put("type", it) }
                put("text", NO_USER_REPLY_BOUNDARY)
            })))
        } else {
            put(contentField, NO_USER_REPLY_BOUNDARY)
        }
    }

    fun isBoundary(entry: JsonElement): Boolean = entry === boundary

    fun separate(request: JsonObject): JsonObject {
        val history = request[historyField] as? JsonArray ?: return request
        val separated = separate(history)
        return if (separated === history) request else JsonObject(request + (historyField to separated))
    }

    private fun separate(history: JsonArray): JsonArray {
        var precedingWasAssistantText = false
        var separated: MutableList<JsonElement>? = null
        history.forEachIndexed { index, entry ->
            val isAssistantText = isAssistantText(entry)
            if (precedingWasAssistantText && isAssistantText) {
                val result = separated ?: history.subList(0, index).toMutableList().also { separated = it }
                result.add(boundary)
            }
            separated?.add(entry)
            precedingWasAssistantText = isAssistantText
        }
        return separated?.let(::JsonArray) ?: history
    }

    private fun isAssistantText(entry: JsonElement): Boolean {
        val message = entry as? JsonObject ?: return false
        if (message["role"].stringValue() != assistantRole) return false
        if ("tool_calls" in message || "function_call" in message) return false
        if (this == RESPONSES && "type" in message && message["type"].stringValue() != "message") return false

        return when (val content = message[contentField]) {
            is JsonPrimitive -> contentField == "content" &&
                content.stringValue()?.let { it.isNotBlank() && !it.isHistoricalToolText() } == true
            is JsonArray -> {
                var hasText = false
                content.all { element ->
                    val part = element as? JsonObject ?: return@all false
                    val type = part["type"].stringValue()
                    if (this == CLAUDE && type in CLAUDE_REASONING_TYPES) return@all true
                    val text = part["text"].stringValue() ?: return@all false
                    if (text.isHistoricalToolText()) return@all false
                    if (this == GOOGLE) {
                        val isThought = (part["thought"] as? JsonPrimitive)?.booleanOrNull == true
                        hasText = hasText || (!isThought && text.isNotBlank())
                        part.keys.all { it == "text" || it == "thoughtSignature" || it == "thought" }
                    } else {
                        hasText = hasText || text.isNotBlank()
                        type == assistantTextType || (this == RESPONSES && type == "input_text")
                    }
                } && hasText
            }
            else -> false
        }
    }
}

private val CLAUDE_REASONING_TYPES = setOf("thinking", "redacted_thinking")

private fun JsonElement?.stringValue(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

// Older Gemini histories and relay compatibility requests can project tool records as text.
private fun String.isHistoricalToolText(): Boolean =
    startsWith("[Historical tool call: ") ||
        startsWith("[Historical tool result: ") ||
        startsWith("[Historical tool response]")
