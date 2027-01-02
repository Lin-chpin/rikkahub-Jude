package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.ChatVoiceReplySegmentType
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.voice.CHAT_VOICE_REPLY_TOOL_NAME
import me.rerere.rikkahub.data.voice.chatVoiceReply
import me.rerere.rikkahub.data.voice.chatVoiceReplyDraft
import me.rerere.rikkahub.data.voice.chatVoiceReplyError
import me.rerere.rikkahub.data.voice.isStandaloneVoiceCallRecord

internal class ConversationCompressionDiagnosticsRecorder {
    fun recordCompression(
        source: CompressionSource,
        estimatedTokens: Long,
        triggerTokens: Int,
        count: Int,
        durationMs: Long,
        result: String,
    ) {
        DiagnosticLogStore.record(DiagnosticEventKind.COMPRESSION_STAGE, mapOf(
            DiagnosticField.SOURCE to DiagnosticValue.EnumValue(source.name.lowercase()),
            DiagnosticField.ESTIMATED_TOKENS to DiagnosticValue.NumberValue(estimatedTokens),
            DiagnosticField.TRIGGER_TOKENS to DiagnosticValue.NumberValue(triggerTokens.toLong()),
            DiagnosticField.COUNT to DiagnosticValue.NumberValue(count.toLong()),
            DiagnosticField.DURATION_MS to DiagnosticValue.NumberValue(durationMs),
            DiagnosticField.RESULT to DiagnosticValue.EnumValue(result),
        ))
    }

    fun recordFailure(stage: String, error: Throwable? = null) {
        if (error is CancellationException) return
        DiagnosticLogStore.record(
            DiagnosticEventKind.TEXT_LOG,
            buildMap {
                put(DiagnosticField.TAG, DiagnosticValue.EnumValue("CompressionDiagnostics"))
                put(DiagnosticField.STAGE, DiagnosticValue.EnumValue(stage))
                put(DiagnosticField.RESULT, DiagnosticValue.EnumValue("failed"))
                error?.let { put(DiagnosticField.EXCEPTION_TYPES, DiagnosticLogStore.exceptionTypes(it)) }
            },
        )
    }
}

/** Only for explicit diagnostic exports. Never include identifiers, message text or tool arguments. */
internal fun Conversation.compressionDiagnosticSnapshot(): JsonObject {
    val activeIds = activeCompressedMessageNodeIds
    var variants = 0
    var visible = 0
    var covered = 0
    var tools = 0
    var executed = 0
    var drafts = 0
    var replies = 0
    var voiceSegments = 0
    var audioSegments = 0
    var emptyAudioSegments = 0
    val errors = mutableMapOf<String, Int>()
    for (node in messageNodes) {
        variants += node.messages.size
        if (node.id !in activeIds) visible++
        if (node.id in compressedMessageNodeIds) covered++
        val message = node.currentMessage
        if (message.isStandaloneVoiceCallRecord()) continue
        for (part in message.parts) {
            if (part !is UIMessagePart.Tool || part.toolName != CHAT_VOICE_REPLY_TOOL_NAME) continue
            tools++
            if (part.isExecuted) executed++
            part.chatVoiceReplyError()?.code?.name?.let { code ->
                errors[code] = errors.getOrDefault(code, 0) + 1
            }
        }
        val reply = message.chatVoiceReply()
        if (reply == null) {
            if (message.chatVoiceReplyDraft() != null) drafts++
            continue
        }
        replies++
        for (segment in reply.segments) {
            if (segment.type != ChatVoiceReplySegmentType.VOICE) continue
            voiceSegments++
            audioSegments += segment.audioSegments.size
            if (segment.audioSegments.isEmpty()) emptyAudioSegments++
        }
    }

    return buildJsonObject {
        put("nodes", messageNodes.size)
        put("variants", variants)
        put("visible", visible)
        put("storedCompressed", compressedMessageNodeIds.size)
        put("activeCompressed", activeIds.size)
        put("hasUnloadedCompressedNodes", hasUnloadedCompressedNodes)
        // Archived nodes may be intentionally absent from a live session.
        if (!hasUnloadedCompressedNodes) {
            put("danglingCompressed", compressedMessageNodeIds.size - covered)
            put("allNodesCovered", messageNodes.isNotEmpty() && covered == messageNodes.size)
        }
        put("summaryChars", compressedSummary?.length ?: 0)
        put("voiceTools", tools)
        put("voiceToolExecuted", executed)
        put("voiceToolPending", tools - executed)
        put("voiceToolErrors", buildJsonObject {
            errors.forEach { (code, count) -> put(code, count) }
        })
        put("voiceDrafts", drafts)
        put("voiceReplies", replies)
        put("voiceSegments", voiceSegments)
        put("voiceAudioSegments", audioSegments)
        put("voiceEmptyAudioSegments", emptyAudioSegments)
    }
}
