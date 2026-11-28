package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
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
