package me.rerere.rikkahub.personal.heartbeat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.voice.CHAT_VOICE_REPLY_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.REQUEST_VOICE_CALL_TOOL_NAME
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.voice.ChatVoiceReplyMaterializationTarget
import me.rerere.rikkahub.data.voice.chatVoiceReply
import me.rerere.rikkahub.data.voice.findChatVoiceReplyMaterializationTarget
import me.rerere.rikkahub.data.voice.withChatVoiceReplyPlainText

private val passMarker = Regex("\\[PASS]", RegexOption.IGNORE_CASE)

internal data class HeartbeatReplyContent(
    val text: String,
    val explicitPass: Boolean,
    val voiceTarget: ChatVoiceReplyMaterializationTarget?,
)

internal fun resolveHeartbeatReplyContent(
    generatedReply: UIMessage?,
    generatedMessages: List<UIMessage>,
    allowVoice: Boolean,
): HeartbeatReplyContent {
    val replyText = generatedReply?.toText().orEmpty()
    val explicitPass = passMarker.containsMatchIn(replyText)
    val voiceTarget = if (allowVoice && !explicitPass) {
        findChatVoiceReplyMaterializationTarget(generatedMessages, emptySet())
    } else null
    // A voice-only tool turn intentionally has no assistant prose.
    val transcript = voiceTarget?.let { it.replyMessage.withChatVoiceReplyPlainText(it.parsedReply).toText() }
    return HeartbeatReplyContent(
        text = (transcript ?: replyText).replace(passMarker, "").trim(),
        explicitPass = explicitPass,
        voiceTarget = voiceTarget,
    )
}

internal fun UIMessage.heartbeatDeliveryMessage(
    text: String,
    voiceReply: UIMessage?,
    sentinelEvidence: List<UIMessagePart>,
    toolCalls: UIMessageAnnotation.HeartbeatToolCalls? = null,
): UIMessage = copy(
    parts = listOf(UIMessagePart.Text(text)) + sentinelEvidence.filterNot { it is UIMessagePart.Tool },
    // Tool cards stay local to this annotation so providers do not replay the synthetic turn.
    annotations = listOfNotNull(voiceReply?.chatVoiceReply(), toolCalls) +
        annotations.filterIsInstance<UIMessageAnnotation.StreamOutputStopped>(),
)

internal fun heartbeatToolCalls(
    messages: List<UIMessage>,
    includeSentinel: Boolean = false,
): UIMessageAnnotation.HeartbeatToolCalls? {
    val calls = messages.asSequence()
        .filter { it.role == MessageRole.ASSISTANT }
        .flatMap { it.getTools().asSequence() }
        .filter {
            it.isExecuted && (it.toolName !in dedicatedHeartbeatTools ||
                (includeSentinel && it.toolName == SentinelRun.NAME))
        }
        .mapNotNull { tool ->
            val output = tool.output.filterIsInstance<UIMessagePart.Text>().map { UIMessagePart.Text(it.text) }
            tool.copy(output = output, metadata = null).takeIf { it.isExecuted }
        }
        .toList()
    return calls.takeIf { it.isNotEmpty() }?.let { UIMessageAnnotation.HeartbeatToolCalls(it) }
}

private val dedicatedHeartbeatTools = setOf(
    SentinelRun.NAME,
    REQUEST_VOICE_CALL_TOOL_NAME,
    CHAT_VOICE_REPLY_TOOL_NAME,
)
