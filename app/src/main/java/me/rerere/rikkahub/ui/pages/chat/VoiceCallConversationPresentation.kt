package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.voice.voiceCallRecord
import kotlin.uuid.Uuid

internal fun Conversation.forNormalChatDisplay(revealNodeId: Uuid? = null): Conversation {
    val completedCallMessageIds = messageNodes
        .asSequence()
        .flatMap { it.messages.asSequence() }
        .mapNotNull { message ->
            message.voiceCallRecord()?.takeIf { it.standalone }
        }
        .flatMap { it.messageIds.asSequence() }
        .toSet()
    if (completedCallMessageIds.isEmpty()) return this

    return copy(
        // Keep call messages in storage for history playback, but project them out
        // of normal chat once the record owns their presentation. A direct link can reveal its target.
        messageNodes = messageNodes.filterNot { node ->
            node.id != revealNodeId && node.currentMessage.id.toString() in completedCallMessageIds
        },
    )
}
