package me.rerere.rikkahub.data.voice

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

// Ordinary replies may discuss a tag literally. Only a leading speech directive is control data.
internal fun String.withoutLeakedVoicePace(): String {
    if (!contains("pace", true) && !contains("speed", true)) return this
    var fence: String? = null
    return split('\n').joinToString("\n") { line ->
        val text = line.trimStart(' ')
        val delimiter = when {
            text.startsWith("```") -> "```"
            text.startsWith("~~~") -> "~~~"
            else -> null
        }
        if (delimiter != null) {
            if (fence == null) fence = delimiter else if (fence == delimiter) fence = null
            return@joinToString line
        }
        val indent = line.length - text.length
        if (fence != null || indent >= 4) return@joinToString line
        var ticks = 0
        var sentenceStart = true
        var i = 0
        buildString(line.length) {
            while (i < line.length) {
                val ch = line[i]
                if (ch == '`') {
                    val from = i
                    while (i < line.length && line[i] == '`') i++
                    val count = i - from
                    if (ticks == 0) ticks = count else if (ticks == count) ticks = 0
                    append(line, from, i)
                    sentenceStart = false
                    continue
                }
                if (ticks == 0 && sentenceStart && ch in "[［【(（") {
                    val marker = VOICE_PACE_MARKER_REGEX.matchAt(line, i)
                    if (marker != null && line.getOrNull(marker.range.last + 1) != '(') {
                        i = marker.range.last + 1
                        while (i < line.length && line[i] in " \t") i++
                        continue
                    }
                }
                if (!ch.isWhitespace()) sentenceStart = ch in "。！？.!?"
                append(ch)
                i++
            }
        }
    }
}

// Keep the original tool arguments for local playback, retries and editing.
private fun UIMessagePart.Tool.forPaceHistory(): UIMessagePart.Tool {
    if (!isExecuted || toolName != CHAT_VOICE_REPLY_TOOL_NAME) return this
    val args = inputAsJson() as? JsonObject ?: return this
    val segments = args["segments"] as? JsonArray ?: return this
    var changed = false
    val projected = segments.map { entry ->
        val segment = entry as? JsonObject ?: return@map entry
        val raw = (segment["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val clean = if ((segment["type"] as? JsonPrimitive)?.content == "voice") {
            raw?.takeIf { VOICE_PACE_MARKER_REGEX.containsMatchIn(it) }?.withoutVoicePaceMarkers() ?: raw
        } else raw?.withoutLeakedVoicePace()
        if (raw == clean && "pace" !in segment) return@map entry
        changed = true
        val fields = segment.toMutableMap()
        fields.remove("pace")
        if (clean != null) fields["text"] = JsonPrimitive(clean)
        JsonObject(fields)
    }
    if (!changed) return this
    return copy(input = JsonObject(args + ("segments" to JsonArray(projected))).toString())
}

internal fun UIMessage.withoutLeakedVoicePace(history: Boolean = false): UIMessage {
    if (role != MessageRole.ASSISTANT) return this
    var edited: MutableList<UIMessagePart>? = null
    parts.forEachIndexed { index, part ->
        val clean = when {
            part is UIMessagePart.Text -> {
                val value = part.text.withoutLeakedVoicePace()
                if (value == part.text) part else part.copy(text = value)
            }
            history && part is UIMessagePart.Tool -> part.forPaceHistory()
            else -> part
        }
        if (clean !== part) {
            val updated = edited ?: parts.toMutableList().also { edited = it }
            updated[index] = clean
        }
    }
    return edited?.let { copy(parts = it) } ?: this
}
