package me.rerere.ai.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.abnormalFinishReason
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import java.util.EnumMap

// Provider callbacks and the collector run on different threads. Retain counts, never payloads.
class GenerationResponseDiagnostics(
    private val request: GenerationRequestCorrelation,
    private val modelId: String,
) {
    internal val stepId = System.nanoTime() and Long.MAX_VALUE
    private val counts = EnumMap<DiagnosticField, Long>(DiagnosticField::class.java)
    private var finishReason: String? = null
    private var toolName: String? = null
    private var streamEnd: String? = null
    @Volatile var failureStage: String? = null
    private var wireObserved = false
    @Volatile var inlineTranslationAttached: Boolean = false

    private fun increment(field: DiagnosticField, amount: Int = 1) {
        counts[field] = (counts[field] ?: 0L) + amount
    }

    @Synchronized
    fun wireEvent() {
        wireObserved = true
        increment(DiagnosticField.WIRE_EVENTS)
    }

    @Synchronized
    fun invalidEnvelope() {
        increment(DiagnosticField.MALFORMED_FRAMES)
        increment(DiagnosticField.IGNORED_FRAMES)
    }

    @Synchronized
    fun ignored() {
        increment(DiagnosticField.IGNORED_FRAMES)
    }

    @Synchronized
    fun end(success: Boolean) {
        wireObserved = true
        streamEnd = if (success) "closed" else "failed"
    }

    // Inspect the original shape before a parser can skip a frame or throw on a bad call.
    @Synchronized
    fun frame(response: JsonObject) {
        wireObserved = true
        increment(DiagnosticField.RESPONSE_FRAMES)
        val candidates = response["candidates"] as? JsonArray
        var malformed = "candidates" in response && candidates == null
        increment(DiagnosticField.CANDIDATE_COUNT, candidates?.size ?: 0)
        if (candidates.isNullOrEmpty()) {
            increment(DiagnosticField.EMPTY_CANDIDATE_FRAMES)
            if (response["usageMetadata"] is JsonObject) increment(DiagnosticField.USAGE_ONLY_FRAMES)
        }
        for (candidate in candidates.orEmpty()) {
            val obj = candidate as? JsonObject
            if (obj == null) {
                malformed = true
                continue
            }
            (obj["finishReason"] as? JsonPrimitive)?.contentOrNull?.let {
                if (finishReason == null || finishReason == "STOP") finishReason = it.takeIf { s -> s.length <= 64 } ?: "UNKNOWN"
            }
            val content = obj["content"] as? JsonObject
            val parts = content?.get("parts") as? JsonArray
            if (("content" in obj && content == null) || (content != null && "parts" in content && parts == null)) {
                malformed = true
            }
            increment(DiagnosticField.RAW_PARTS, parts?.size ?: 0)
            for (item in parts.orEmpty()) {
                val part = item as? JsonObject
                if (part == null) {
                    malformed = true
                    continue
                }
                val text = part["text"] as? JsonPrimitive
                if ("text" in part && text?.isString != true) malformed = true
                if (!text?.contentOrNull.isNullOrBlank()) {
                    val thought = (part["thought"] as? JsonPrimitive)?.booleanOrNull == true
                    increment(if (thought) DiagnosticField.RAW_THOUGHT_PARTS else DiagnosticField.RAW_TEXT_PARTS)
                }
                if ("functionCall" in part) {
                    increment(DiagnosticField.RAW_TOOL_CALLS)
                    val call = part["functionCall"] as? JsonObject
                    val name = (call?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    if (name.isNullOrBlank() || (call != null && "args" in call && call["args"] !is JsonObject)) {
                        increment(DiagnosticField.MALFORMED_TOOL_CALLS)
                    }
                    if (name != null) rememberTool(name)
                }
            }
        }
        if (malformed) increment(DiagnosticField.MALFORMED_FRAMES)
    }

    private fun rememberTool(name: String) {
        val safe = diagnosticToolName(name)
        toolName = if (toolName == null || toolName == safe) safe else "multiple"
    }

    @Synchronized
    fun consumed(chunk: MessageChunk, outputParts: Int) {
        increment(DiagnosticField.OUTPUT_PARTS, outputParts)
        increment(DiagnosticField.PARSED_CHUNKS)
        abnormalFinishReason(chunk.choices.firstOrNull()?.finishReason)?.let { finishReason = it }
        for (choice in chunk.choices) {
            for (part in (choice.delta ?: choice.message)?.parts.orEmpty()) {
                if (part is UIMessagePart.Tool) {
                    increment(DiagnosticField.PARSED_TOOL_CALLS)
                    rememberTool(part.toolName)
                }
            }
        }
    }

    @Synchronized
    fun summary(): Map<DiagnosticField, DiagnosticValue> = buildMap {
        put(DiagnosticField.STEP_ID, DiagnosticValue.NumberValue(stepId))
        put(DiagnosticField.INLINE_TRANSLATION_ATTACHED, DiagnosticValue.BooleanValue(inlineTranslationAttached))
        // Absence means this provider did not expose the wire format. Zero means it was observed.
        if (wireObserved) {
            for (key in wireCounters) put(key, DiagnosticValue.NumberValue(counts[key] ?: 0L))
        }
        for (key in parsedCounters) put(key, DiagnosticValue.NumberValue(counts[key] ?: 0L))
        finishReason?.let { put(DiagnosticField.FINISH_REASON, DiagnosticValue.EnumValue(it)) }
        streamEnd?.let { put(DiagnosticField.STREAM_END, DiagnosticValue.EnumValue(it)) }
        toolName?.let { put(DiagnosticField.TOOL_NAME, DiagnosticValue.ToolNameValue(it)) }
        failureStage?.let { put(DiagnosticField.FAILURE_STAGE, DiagnosticValue.EnumValue(it)) }
    }

    fun tool(
        name: String,
        result: String,
        phase: String? = null,
        error: Throwable? = null,
        voiceError: String? = null,
        materialization: Boolean = false,
        count: Int? = null,
        transcriptStripped: Boolean = false,
        translatedSegment: Boolean = false,
    ) {
        val stage = if (materialization) "voice_materialization" else "tool_execution"
        DiagnosticLogStore.record(DiagnosticEventKind.GENERATION_STAGE, buildMap {
            put(DiagnosticField.STAGE, DiagnosticValue.EnumValue(stage))
            put(DiagnosticField.SOURCE, DiagnosticValue.EnumValue("Normal"))
            put(DiagnosticField.STEP_ID, DiagnosticValue.NumberValue(stepId))
            put(DiagnosticField.MODEL_ID, DiagnosticValue.ModelIdValue(modelId))
            request.conversationTag?.let { put(DiagnosticField.CONVERSATION_TAG, DiagnosticValue.ConversationTagValue(it)) }
            put(DiagnosticField.TURN, DiagnosticValue.NumberValue(request.turn.toLong()))
            put(DiagnosticField.TOOL_CONTINUATION_INDEX, DiagnosticValue.NumberValue(request.toolContinuationIndex.toLong()))
            put(DiagnosticField.TOOL_NAME, DiagnosticValue.ToolNameValue(diagnosticToolName(name)))
            put(DiagnosticField.RESULT, DiagnosticValue.EnumValue(result))
            if (materialization) {
                put(DiagnosticField.VOICE_REPLY_TRANSCRIPT_STRIPPED, DiagnosticValue.BooleanValue(transcriptStripped))
                put(DiagnosticField.INLINE_TRANSLATION_ATTACHED, DiagnosticValue.BooleanValue(translatedSegment || inlineTranslationAttached))
            }
            count?.let { put(DiagnosticField.COUNT, DiagnosticValue.NumberValue(it.toLong())) }
            phase?.let { put(DiagnosticField.FAILURE_STAGE, DiagnosticValue.EnumValue(it)) }
            error?.let { put(DiagnosticField.EXCEPTION_TYPES, DiagnosticLogStore.exceptionTypes(it)) }
            voiceError?.let { put(DiagnosticField.VOICE_ERROR, DiagnosticValue.EnumValue(it)) }
        })
    }
}

private val wireCounters = listOf(
    DiagnosticField.WIRE_EVENTS, DiagnosticField.RESPONSE_FRAMES, DiagnosticField.MALFORMED_FRAMES,
    DiagnosticField.CANDIDATE_COUNT, DiagnosticField.EMPTY_CANDIDATE_FRAMES, DiagnosticField.USAGE_ONLY_FRAMES,
    DiagnosticField.RAW_PARTS, DiagnosticField.RAW_TEXT_PARTS, DiagnosticField.RAW_THOUGHT_PARTS,
    DiagnosticField.RAW_TOOL_CALLS, DiagnosticField.MALFORMED_TOOL_CALLS, DiagnosticField.IGNORED_FRAMES,
)
private val parsedCounters = listOf(
    DiagnosticField.PARSED_CHUNKS, DiagnosticField.PARSED_TOOL_CALLS, DiagnosticField.OUTPUT_PARTS,
)

// Unknown and MCP identifiers can contain names supplied by the user or the model.
private fun diagnosticToolName(name: String): String = when (name) {
    "text_to_speech", "generate_image", "request_voice_call", "memory_tool", "emergent_memory",
    "load_tools", "search_tools", "list_server_tools", "search_web", "scrape_web", "get_time_info",
    "use_skill", "post_moment", "delete_moment", "get_local_weather", "eval_javascript",
    "clipboard_tool", "ask_user", "get_device_usage_stats", "usage_lock_control",
    "post_anonymous_question", "delete_anonymous_question" -> name
    else -> if (name.startsWith("mcp__")) "mcp" else "other"
}
