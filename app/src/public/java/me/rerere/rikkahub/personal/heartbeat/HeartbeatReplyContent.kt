package me.rerere.rikkahub.personal.heartbeat

import me.rerere.ai.ui.UIMessage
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
): UIMessage = copy(
    parts = listOf(UIMessagePart.Text(text)) + sentinelEvidence,
    // The heartbeat's synthetic user turn is transient, so only persist the playable result.
    annotations = listOfNotNull(voiceReply?.chatVoiceReply()),
)
