package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

internal class ConversationStreamProjection(
    private val nanoTime: () -> Long = System::nanoTime,
    private val waitMillis: suspend (Long) -> Unit = { delay(it) },
) {
    private data class PublishedMessage(val id: Uuid, val position: Int, val nodeIndex: Int)

    // A provider ID that collides with hidden history must stay remapped through the final tool flush.
    private val replacementIds = mutableMapOf<Uuid, Uuid>()

    private fun UIMessage.forProjection(): UIMessage =
        replacementIds[id]?.let { copy(id = it) } ?: this

    private var lastPublished: PublishedMessage? = null
    private var lastProjection: Conversation? = null
    private var lastPublishedAtNanos = 0L
    private var pendingMessages: List<UIMessage>? = null
    private var refreshJob: Job? = null

    fun publishStreaming(
        scope: CoroutineScope,
        session: ConversationSession,
        generationJob: Job,
        messages: List<UIMessage>,
        onPublished: (UIMessage) -> Unit = {},
    ) {
        if (messages.isEmpty()) return
        session.updateGenerationState(generationJob) { current ->
            val now = nanoTime()
            val remaining = remainingNanos(messages, now)
            if (remaining <= 0) {
                val updated = publish(current, messages, now, force = true)
                if (updated !== current) onPublished(messages.last())
                return@updateGenerationState updated
            }

            // Keep the original deadline even if the provider keeps sending new snapshots.
            pendingMessages = messages
            if (refreshJob == null) {
                refreshJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    waitMillis((remaining + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
                    session.updateInitializedState { live ->
                        // A newer frame or a forced flush may have won the session lock first.
                        if (refreshJob !== coroutineContext.job || !isActive ||
                            session.getJob() !== generationJob || !generationJob.isActive
                        ) return@updateInitializedState live
                        val latest = checkNotNull(pendingMessages)
                        refreshJob = null
                        publish(live, latest, nanoTime(), force = true).also { onPublished(latest.last()) }
                    }
                }
            }
            current
        }
    }

    private fun remainingNanos(messages: List<UIMessage>, nowNanos: Long): Long {
        val id = messages.lastOrNull()?.id ?: return 0
        if (lastPublished?.id != (replacementIds[id] ?: id)) return 0
        return UPDATE_INTERVAL_NANOS - (nowNanos - lastPublishedAtNanos)
    }

    fun publish(
        conversation: Conversation,
        messages: List<UIMessage>,
        nowNanos: Long,
        force: Boolean = false,
    ): Conversation {
        if (!force && remainingNanos(messages, nowNanos) > 0) return conversation
        refreshJob?.cancel()
        refreshJob = null
        pendingMessages = null
        val incoming = messages.lastOrNull() ?: return conversation
        var latest = incoming.forProjection()
        val previous = lastPublished
        val sameMessage = previous?.id == latest.id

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
        const val NANOS_PER_MILLISECOND = 1_000_000L
        const val UPDATE_INTERVAL_NANOS = 50 * NANOS_PER_MILLISECOND
    }
}
