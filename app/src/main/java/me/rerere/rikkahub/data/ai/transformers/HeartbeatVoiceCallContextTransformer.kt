package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.isHeartbeatVoiceCall

internal object HeartbeatVoiceCallContextTransformer : InputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> =
        withHeartbeatVoiceCallContext(messages)
}

internal fun withHeartbeatVoiceCallContext(messages: List<UIMessage>): List<UIMessage> = buildList {
    for (message in messages) {
        val hasInvitation = message.role == MessageRole.ASSISTANT &&
            message.parts.any { it is UIMessagePart.Tool && it.isHeartbeatVoiceCall() }
        if (hasInvitation) {
            // The scheduler's user turn was never stored. Restore a request-only predecessor for native tool history.
            add(UIMessage.user("[Scheduled heartbeat. The assistant may proactively invite the user to a voice call.]")
                .copy(createdAt = message.createdAt))
            // Evidence from earlier observation steps is still available in chat. The invitation is its own tool turn.
            add(message.copy(parts = message.parts.filterNot {
                it is UIMessagePart.Image || (it is UIMessagePart.Tool && !it.isHeartbeatVoiceCall())
            }))
        } else {
            add(message)
        }
    }
}
