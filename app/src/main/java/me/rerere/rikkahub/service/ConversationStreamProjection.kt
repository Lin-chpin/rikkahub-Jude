package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

internal class ConversationStreamProjection {
    private data class PublishedMessage(val id: Uuid, val position: Int, val nodeIndex: Int)

    private var lastPublished: PublishedMessage? = null
    private var lastPublishedAtNanos = 0L

    fun publish(
        conversation: Conversation,
        messages: List<UIMessage>,
        nowNanos: Long,
        force: Boolean = false,
    ): Conversation {
        val latest = messages.lastOrNull() ?: return conversation
        val previous = lastPublished
        val sameMessage = previous?.id == latest.id
        if (sameMessage && !force && nowNanos - lastPublishedAtNanos < UPDATE_INTERVAL_NANOS) {
            return conversation
        }

        var base = conversation
        if (previous != null && !sameMessage && previous.position < messages.lastIndex) {
            // The next provider step includes the previous tool result even if its UI update was throttled.
            val finalized = messages[previous.position]
            val stored = base.messageNodes.getOrNull(previous.nodeIndex)?.currentMessage
            if (finalized.id == previous.id && stored?.id == previous.id && stored != finalized) {
                base = base.updateMessageAtNodeIndex(previous.nodeIndex, finalized)
            }
        }
        val nodeIndex = previous?.takeIf { sameMessage }?.nodeIndex
            ?: base.visibleMessageNodeIndexAt(messages.lastIndex)
        val updated = base.updateMessageAtNodeIndex(nodeIndex, latest)
        lastPublished = PublishedMessage(latest.id, messages.lastIndex, nodeIndex ?: updated.messageNodes.lastIndex)
        lastPublishedAtNanos = nowNanos
        return updated
    }

    private companion object {
        const val UPDATE_INTERVAL_NANOS = 50_000_000L
    }
}
