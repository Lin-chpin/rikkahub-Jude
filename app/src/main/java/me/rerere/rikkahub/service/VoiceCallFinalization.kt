package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.VoiceCallAudioSegment
import me.rerere.ai.ui.finishPendingTools
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.rikkahub.data.ai.tools.REQUEST_VOICE_CALL_TOOL_NAME
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.voice.VoiceCallSpeechSource
import me.rerere.rikkahub.data.voice.standaloneVoiceCallRecord
import me.rerere.rikkahub.data.voice.withoutVoiceCallAudioTagsForNormalContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

private val VOICE_CALL_ENDED_TOOL_STATUS = """
    Voice-call state: ENDED. The call has been disconnected.
    The call-specific audio-tag policy no longer applies after hangup.
""".trimIndent()

internal class VoiceCallFinalization(
    val call: VoiceCallSpeechSource,
    val toolCallId: String?,
    val failureMessage: String?,
    val durationSeconds: Int,
    val awaitAudioSaves: suspend () -> Unit,
    val audioSnapshot: () -> Map<String, List<VoiceCallAudioSegment>>,
)

// Register before dismissing. A new turn needs the ended event, but must neither cancel the
// previous call's save nor wait for a late audio callback. Capture its barrier before enqueueing.
internal class VoiceCallFinalizations(private val scope: CoroutineScope) {
    private val records = ConcurrentHashMap<Uuid, CompletableDeferred<Unit>>()

    fun pendingRecord(id: Uuid): Job? = records[id]

    fun start(id: Uuid, generation: Job?, persist: suspend (recordSaved: () -> Unit) -> Unit): Job {
        val saved = CompletableDeferred<Unit>()
        val previous = records.put(id, saved)
        generation?.cancel()
        fun release() {
            saved.complete(Unit)
            records.remove(id, saved)
        }
        return scope.launch(Dispatchers.IO) {
            previous?.join()
            generation?.join()
            persist(::release)
        }.also { it.invokeOnCompletion { release() } }
    }
}

internal fun Conversation.finishVoiceCall(
    close: VoiceCallFinalization,
    audio: Map<String, List<VoiceCallAudioSegment>>,
    cancelTool: (UIMessagePart.Tool) -> UIMessagePart.Tool,
): Conversation {
    val call = close.call
    if (standaloneVoiceCallRecord(call.callId) != null) return this
    val owned = call.messageIds.value
    val nodes = messageNodes.map { node ->
        val messages = node.messages.map clean@{ message ->
            val cleaned = if (message.id in owned) {
                message.finishPendingTools(cancelTool).withoutVoiceCallAudioTagsForNormalContext()
            } else message
            val toolId = close.toolCallId ?: return@clean cleaned
            if (!cleaned.parts.any { it is UIMessagePart.Tool && it.toolName == REQUEST_VOICE_CALL_TOOL_NAME && it.toolCallId == toolId }) {
                return@clean cleaned
            }
            val result = buildJsonObject {
                put("success", close.failureMessage == null)
                put("status", if (close.failureMessage == null) "ended" else "failed")
                put("message", VOICE_CALL_ENDED_TOOL_STATUS)
                close.failureMessage?.let { put("error", it) }
            }
            cleaned.copy(parts = cleaned.parts.map { part ->
                if (part is UIMessagePart.Tool && part.toolName == REQUEST_VOICE_CALL_TOOL_NAME && part.toolCallId == toolId) {
                    part.copy(output = listOf(UIMessagePart.Text(result.toString())))
                } else part
            })
        }
        if (messages == node.messages) node else node.copy(messages = messages)
    }
    val messages = call.messagesInCall(nodes.map { it.currentMessage }, owned)
    if (messages.none { it.toText().isNotBlank() }) return copy(messageNodes = nodes)
    val ids = messages.mapTo(mutableSetOf()) { it.id.toString() }
    val record = UIMessageAnnotation.VoiceCallRecord(
        callId = call.callId,
        durationSeconds = close.durationSeconds,
        cardAnchor = messages.any { message ->
            (message.role == MessageRole.ASSISTANT && message.toText().isNotBlank()) ||
                message.annotations.any { it is UIMessageAnnotation.VoiceCallImageAttachment }
        },
        standalone = true,
        messageIds = ids,
        audioSegmentsByMessageId = audio.filterKeys { it in ids },
        pendingEndedEvent = true,
    )
    val card = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), annotations = listOf(record))
    return copy(messageNodes = nodes + card.toMessageNode())
}

internal fun Conversation.withFinalVoiceCallAudio(
    callId: String,
    audio: Map<String, List<VoiceCallAudioSegment>>,
): Conversation {
    val record = standaloneVoiceCallRecord(callId) ?: return this
    val updated = record.copy(audioSegmentsByMessageId = audio.filterKeys { it in record.messageIds })
    return copy(messageNodes = messageNodes.map { node ->
        if (record !in node.currentMessage.annotations) node else node.copy(
            messages = node.messages.map { message ->
                if (message !== node.currentMessage) message else message.copy(
                    annotations = message.annotations.map { if (it == record) updated else it }
                )
            }
        )
    })
}

internal fun recordHangupDuration(field: DiagnosticField, startedNanos: Long) {
    val millis = (System.nanoTime() - startedNanos) / 1_000_000
    DiagnosticLogStore.record(
        DiagnosticEventKind.TEXT_LOG,
        mapOf(
            DiagnosticField.TAG to DiagnosticValue.EnumValue("VoiceCallFlow"),
            field to DiagnosticValue.NumberValue(millis),
        ),
    )
}
