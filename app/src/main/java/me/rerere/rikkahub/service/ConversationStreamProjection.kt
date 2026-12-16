package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

internal class ConversationStreamProjection {
    private data class PublishedMessage(val id: Uuid, val position: Int, val nodeIndex: Int)

    // A provider ID that collides with hidden history must stay remapped through the final tool flush.
    private val replacementIds = mutableMapOf<Uuid, Uuid>()

    private fun UIMessage.forProjection(): UIMessage =
        replacementIds[id]?.let { copy(id = it) } ?: this

    private var lastPublished: PublishedMessage? = null
    private var lastProjection: Conversation? = null
    private var lastPublishedAtNanos = 0L

    fun publish(
        conversation: Conversation,
        messages: List<UIMessage>,
        nowNanos: Long,
        force: Boolean = false,
    ): Conversation {
        val incoming = messages.lastOrNull() ?: return conversation
        var latest = incoming.forProjection()
        val previous = lastPublished
        val sameMessage = previous?.id == latest.id
        if (sameMessage && !force && nowNanos - lastPublishedAtNanos < UPDATE_INTERVAL_NANOS) {
            return conversation
        }

        var base = conversation
        if (previous != null && !sameMessage && previous.position < messages.lastIndex) {
            // The next provider step includes the previous tool result even if its UI update was throttled.
            val finalized = messages[previous.position].forProjection()
            val stored = base.messageNodes.getOrNull(previous.nodeIndex)?.currentMessage
            if (finalized.id == previous.id && stored?.id == previous.id && stored != finalized &&
                (base === lastProjection || previous.nodeIndex in base.generationNodeIndices())
            ) {
                base = base.updateMessageAtNodeIndex(previous.nodeIndex, finalized)
            }
        }
        // Only reuse a position while the projected tree and its visibility are unchanged.
        val nodeIndex = if (sameMessage && base === lastProjection) {
            previous?.nodeIndex
        } else {
            val existing = base.messageNodes.indexOfLast { node -> node.messages.any { it.id == latest.id } }
            if (existing >= 0) {
                if (existing in base.generationNodeIndices()) {
                    existing
                } else {
                    val replacement = Uuid.random()
                    replacementIds[incoming.id] = replacement
                    latest = incoming.copy(id = replacement)
                    null
                }
            } else {
                base.visibleMessageNodeIndexAt(messages.lastIndex)?.takeIf {
                    base.messageNodes[it].currentMessage.role == latest.role
                }
            }
        }
        val updated = base.updateMessageAtNodeIndex(nodeIndex, latest)
        lastProjection = updated
        lastPublished = PublishedMessage(latest.id, messages.lastIndex, nodeIndex ?: updated.messageNodes.lastIndex)
        lastPublishedAtNanos = nowNanos
        return updated
    }

    private companion object {
        const val UPDATE_INTERVAL_NANOS = 50_000_000L
    }
}
