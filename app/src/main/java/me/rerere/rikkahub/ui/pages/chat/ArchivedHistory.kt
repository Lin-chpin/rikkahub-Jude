package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.mcp.mcpTaskRecord
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.components.message.mcpTaskTitle
import kotlin.uuid.Uuid

// The layout can still report pre-insertion indices. Anchor on lazy-list keys to avoid
// treating a freshly prepended page as visible and immediately pulling in the entire archive.
internal inline fun <T> List<T>.nearVisibleRows(keys: List<Uuid>, id: (T) -> Uuid): List<T> {
    if (keys.isEmpty()) return emptyList()
    val first = indexOfFirst { id(it) == keys.first() }
    if (first < 0) return emptyList()
    return subList((first - 6).coerceAtLeast(0), minOf(size, first + keys.size + 6))
}

internal data class HistoryBoundary(val anchor: Uuid, val direction: Int)

// Owned by the expanded list. Never install this projection in the session or pass it to a writer.
internal class ArchivedHistory(
    conversation: Conversation,
    private val fetch: suspend (List<Uuid>) -> List<MessageNode>,
) {
    private val order = conversation.storedNodeOrder.takeIf { conversation.hasUnloadedCompressedNodes }
        ?: conversation.messageNodes.map { it.id }
    private val positions = order.withIndex().associate { it.value to it.index }
    private val archived = conversation.compressionContextNodeIds
    private val ids = order.filter { it in archived }
    private var loaded by mutableStateOf<Map<Uuid, MessageNode>>(emptyMap())
    val empty get() = loaded.isEmpty()

    fun favoriteChanged(id: Uuid, favorite: Boolean) {
        val old = loaded[id] ?: return
        loaded = loaded + (id to old.copy(isFavorite = favorite))
    }

    fun boundary(near: List<Uuid>): HistoryBoundary? {
        for (id in near) {
            val index = positions[id] ?: continue
            for (step in -1..1 step 2) {
                val next = order.getOrNull(index + step) ?: continue
                if (next in archived && next !in loaded) return HistoryBoundary(next, step)
            }
        }
        return null
    }

    suspend fun load(live: Conversation, anchor: Uuid? = null, direction: Int = 0): Boolean {
        val requested = ids.historyPage(anchor, direction).filterNot { it in loaded }
        if (requested.isEmpty()) return if (anchor == null) loaded.isNotEmpty() else anchor in loaded
        val local = live.messageNodes.associateBy { it.id }
        val page = mutableMapOf<Uuid, MessageNode>()
        suspend fun read(missing: List<Uuid>) {
            val stored = missing.filterNot { it in local }
            if (stored.isNotEmpty()) {
                val selected = stored.toSet()
                page.putAll(fetch(stored).filter { it.id in selected }.associateBy { it.id })
                currentCoroutineContext().ensureActive()
            }
            missing.forEach { id -> local[id]?.let { page[id] = it } }
        }
        read(requested)
        // A tool reply can cross a page edge. Extend only while adjacent nodes form the same turn.
        for (step in listOf(-1, 1)) {
            var edge = page[if (step < 0) requested.first() else requested.last()] ?: continue
            while (true) {
                val next = order.getOrNull(positions.getValue(edge.id) + step) ?: break
                if (next !in archived || next in loaded || next in page) break
                val message = edge.currentMessage
                if (step > 0 && !message.hasAssistantToolStep()) break
                if (step < 0 && (message.modelId == null || !message.canContinueToolTurn(message.modelId))) break
                read(listOf(next))
                val neighbor = page[next] ?: break
                val first = if (step < 0) neighbor.currentMessage else message
                val last = if (step < 0) message else neighbor.currentMessage
                if (!first.hasAssistantToolStep() || !last.canContinueToolTurn(first.modelId)) {
                    page.remove(next)
                    break
                }
                edge = neighbor
            }
        }
        currentCoroutineContext().ensureActive()
        loaded = page + loaded
        return if (anchor == null) loaded.isNotEmpty() else anchor in loaded
    }

    fun project(live: Conversation): Conversation {
        val page = loaded
        // Streaming only changes the live tail. Avoid walking every unloaded ID on each token.
        val nodes = if (live.hasUnloadedCompressedNodes) {
            val currentIds = live.messageNodes.mapTo(mutableSetOf()) { it.id }
            (live.messageNodes + page.values.filterNot { it.id in currentIds })
                .sortedBy { positions[it.id] ?: Int.MAX_VALUE }
        } else {
            live.messageNodes.filter { it.id !in archived || it.id in page }
        }
        val gaps = mutableSetOf<Uuid>()
        var previous = -1
        for (node in nodes) {
            val index = positions[node.id] ?: order.size
            if (index > previous + 1) gaps.add(node.id)
            previous = index
        }
        return live.copy(
            messageNodes = nodes,
            hasUnloadedCompressedNodes = page.size < ids.size,
            unloadedCompressedNodeCount = ids.size - page.size,
            unloadedGapsBefore = gaps,
        )
    }
}

internal fun Conversation.historyGaps(showCompressed: Boolean): Set<Uuid> {
    val gaps = gapsBeforeVisibleNodes(showCompressed)
    if (!showCompressed || compressedMessageNodeIds.isEmpty()) return gaps
    return buildSet {
        addAll(gaps)
        for (index in 1 until messageNodes.size) {
            if ((messageNodes[index - 1].id in compressedMessageNodeIds) !=
                (messageNodes[index].id in compressedMessageNodeIds)
            ) add(messageNodes[index].id)
        }
    }
}

internal data class HistoryPreview(val id: Uuid, val user: Boolean, val text: String)

internal fun Conversation.historyPreviews(
    displayed: Conversation,
    query: String,
    expanded: Boolean,
    matches: List<HistoryPreview>,
): List<HistoryPreview> {
    val history = when {
        !expanded -> displayed.messageNodes.filterNot { it.id in compressedMessageNodeIds }
        query.isNotBlank() && !hasUnloadedCompressedNodes -> forNormalChatDisplay().messageNodes
        else -> displayed.messageNodes
    }
    val previews = history.chatTaskRows().mapNotNull { it.preview(query) }
    if (!expanded || query.isBlank() || !hasUnloadedCompressedNodes || matches.isEmpty()) return previews
    val order = storedNodeOrder.withIndex().associate { it.value to it.index }
    return (previews + matches).distinctBy { it.id }.sortedBy { order[it.id] ?: Int.MAX_VALUE }
}

internal fun MessageNode.preview(query: String): HistoryPreview? {
    val message = currentMessage
    val text = message.mcpTaskRecord()?.mcpTaskTitle() ?: message.toText().trim().ifBlank { "[...]" }
    val match = if (query.isBlank()) 0 else text.indexOf(query, ignoreCase = true)
    if (match < 0) return null
    val end = minOf(text.length, match + query.length + 256)
    return HistoryPreview(id, message.role == MessageRole.USER, (if (match == 0) "" else "...") + text.substring(match, end))
}

// Match the selected variant. The index also contains superseded variants of each node.
internal suspend fun searchArchivedMessages(
    query: String,
    ids: Set<Uuid>,
    search: suspend (String) -> List<Uuid>?,
    fetch: suspend (List<Uuid>) -> List<MessageNode>,
): List<HistoryPreview> {
    if (query.isBlank() || ids.isEmpty()) return emptyList()
    val candidates = search(query)?.filterTo(linkedSetOf()) { it in ids } ?: ids
    return buildList {
        for (batch in candidates.chunked(HISTORY_PAGE_SIZE)) {
            currentCoroutineContext().ensureActive()
            fetch(batch).chatTaskRows().mapNotNullTo(this) { it.preview(query) }
        }
    }
}
