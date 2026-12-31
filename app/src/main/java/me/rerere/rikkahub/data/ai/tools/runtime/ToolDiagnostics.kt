package me.rerere.rikkahub.data.ai.tools.runtime

import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.GenerationRequestCorrelation
import me.rerere.ai.util.GenerationResponseDiagnostics
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue

internal class ToolDiagnostics(
    private val mode: String,
    private val requestSource: String,
    private val modelId: String,
    private val request: GenerationRequestCorrelation,
    private val response: GenerationResponseDiagnostics?,
) {
    private fun action(name: String) = when (name) {
        "mcp_call", "mcp_inspect" -> name
        else -> "direct"
    }

    fun summary(fields: Map<DiagnosticField, DiagnosticValue>, calls: List<UIMessagePart.Tool>) {
        val actions = calls.map { action(it.toolName) }.distinct()
        DiagnosticLogStore.record(DiagnosticEventKind.GENERATION_STAGE, buildMap {
            putAll(fields)
            put(DiagnosticField.TOOL_EXPOSURE_MODE, DiagnosticValue.EnumValue(mode))
            // Mixed batches have no single action. Each execution still gets its own event.
            actions.singleOrNull()?.let { put(DiagnosticField.TOOL_PROXY_ACTION, DiagnosticValue.EnumValue(it)) }
        })
    }

    fun record(name: String, result: String, event: ToolEvent? = null, count: Int? = null, voiceError: String? = null) {
        DiagnosticLogStore.record(DiagnosticEventKind.GENERATION_STAGE, buildMap {
            put(DiagnosticField.STAGE, DiagnosticValue.EnumValue("tool_execution"))
            put(DiagnosticField.SOURCE, DiagnosticValue.EnumValue(requestSource))
            put(DiagnosticField.MODEL_ID, DiagnosticValue.ModelIdValue(modelId))
            put(DiagnosticField.TURN, DiagnosticValue.NumberValue(request.turn.toLong()))
            put(DiagnosticField.TOOL_CONTINUATION_INDEX, DiagnosticValue.NumberValue(request.toolContinuationIndex.toLong()))
            request.conversationTag?.let { put(DiagnosticField.CONVERSATION_TAG, DiagnosticValue.ConversationTagValue(it)) }
            response?.summary()?.get(DiagnosticField.STEP_ID)?.let { put(DiagnosticField.STEP_ID, it) }
            put(DiagnosticField.TOOL_EXPOSURE_MODE, DiagnosticValue.EnumValue(mode))
            put(DiagnosticField.TOOL_PROXY_ACTION, DiagnosticValue.EnumValue(action(name)))
            val mcp = name.startsWith("mcp__") || action(name) != "direct"
            val safeName = when {
                mcp -> "mcp"
                event?.source == null -> "other"
                else -> name
            }
            put(DiagnosticField.TOOL_NAME, DiagnosticValue.ToolNameValue(safeName))
            put(DiagnosticField.RESULT, DiagnosticValue.EnumValue(result))
            event?.source?.let { put(DiagnosticField.TOOL_SOURCE, DiagnosticValue.EnumValue(it.name.lowercase())) }
            event?.stage?.let { put(DiagnosticField.FAILURE_STAGE, DiagnosticValue.EnumValue(it)) }
            event?.let { put(DiagnosticField.DURATION_MS, DiagnosticValue.NumberValue(it.elapsedMs)) }
            count?.let { put(DiagnosticField.COUNT, DiagnosticValue.NumberValue(it.toLong())) }
            voiceError?.let { put(DiagnosticField.VOICE_ERROR, DiagnosticValue.EnumValue(it)) }
        })
    }
}
