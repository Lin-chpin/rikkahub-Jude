package me.rerere.ai.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** UTF-8 bytes of classified values in the final provider JSON. Outer request framing is excluded. */
internal data class RequestComposition(
    val systemBytes: Long,
    val historyTextBytes: Long,
    val imageBytes: Long,
    val toolDefinitionBytes: Long,
    val toolResultBytes: Long,
    val audioBytes: Long = 0L,
)

internal fun JsonObject.requestComposition(): RequestComposition {
    val request = (get("request") as? JsonObject)?.takeIf { "contents" in it } ?: this
    var system = listOfNotNull(request["systemInstruction"], request["system"], request["instructions"])
        .sumOf { it.jsonUtf8Size() }
    var history = 0L
    var images = 0L
    var audio = 0L
    var toolResults = 0L

    fun countPart(part: JsonElement) {
        if (part is JsonPrimitive && part.isString) {
            history += part.jsonUtf8Size()
            return
        }
        val block = part as? JsonObject ?: return
        val inlineMedia = (block["inlineData"] ?: block["inline_data"] ?: block["fileData"]
            ?: block["file_data"]) as? JsonObject
        val mime = inlineMedia?.string("mimeType") ?: inlineMedia?.string("mime_type")
        when {
            block.string("type") in TOOL_RESULT_TYPES || "functionResponse" in block || "function_response" in block ->
                toolResults += block.jsonUtf8Size()
            block.string("type") in IMAGE_TYPES || mime?.startsWith("image/") == true ->
                images += block.jsonUtf8Size()
            block.string("type") in AUDIO_TYPES || mime?.startsWith("audio/") == true ->
                audio += block.jsonUtf8Size()
            "text" in block || block.string("type") == "thinking" ->
                history += block.jsonUtf8Size()
        }
    }

    val messages = request["messages"] ?: request["contents"] ?: request["input"]
    if (messages is JsonPrimitive && messages.isString) history += messages.jsonUtf8Size()
    (messages as? JsonArray)?.forEach { message ->
        val entry = message as? JsonObject ?: return@forEach
        val content = entry["content"] ?: entry["parts"]
        when {
            entry.string("role") in SYSTEM_ROLES -> system += content?.jsonUtf8Size() ?: 0L
            entry.string("role") == "tool" || entry.string("type") in TOOL_RESULT_TYPES ->
                toolResults += entry.jsonUtf8Size()
            content is JsonArray -> content.forEach(::countPart)
            content != null -> countPart(content)
            else -> countPart(entry)
        }
        // Chat Completions can send reasoning alongside the regular content.
        entry["reasoning_content"]?.let { history += it.jsonUtf8Size() }
    }

    return RequestComposition(
        systemBytes = system,
        historyTextBytes = history,
        imageBytes = images,
        audioBytes = audio,
        toolDefinitionBytes = (request["tools"] ?: request["functions"])?.jsonUtf8Size() ?: 0L,
        toolResultBytes = toolResults,
    )
}

private val SYSTEM_ROLES = setOf("system", "developer")
private val IMAGE_TYPES = setOf("image", "image_url", "input_image", "output_image")
private val AUDIO_TYPES = setOf("audio", "audio_url", "input_audio")
private val TOOL_RESULT_TYPES = setOf("tool_result", "function_call_output", "custom_tool_call_output")

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

internal fun JsonElement.jsonUtf8Size(): Long = when (this) {
    is JsonObject -> 2L + (size - 1).coerceAtLeast(0) + entries.sumOf { (key, value) ->
        key.quotedJsonUtf8Size() + 1 + value.jsonUtf8Size()
    }
    is JsonArray -> 2L + (size - 1).coerceAtLeast(0) + sumOf { it.jsonUtf8Size() }
    is JsonPrimitive -> if (isString) content.quotedJsonUtf8Size() else content.length.toLong()
}

// Count escaping and UTF-8 without serializing large image strings or tool results a second time.
private fun String.quotedJsonUtf8Size(): Long {
    var size = 2L
    var index = 0
    while (index < length) {
        val char = this[index++]
        size += when {
            char == '"' || char == '\\' || char in "\b\t\n\u000c\r" -> 2
            char < ' ' -> 6
            char < '\u0080' -> 1
            char < '\u0800' -> 2
            char.isHighSurrogate() && index < length && this[index].isLowSurrogate() -> {
                index++
                4
            }
            char.isSurrogate() -> 1
            else -> 3
        }
    }
    return size
}
