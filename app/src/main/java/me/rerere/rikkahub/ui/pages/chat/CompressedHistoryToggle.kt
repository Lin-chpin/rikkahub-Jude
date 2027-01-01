package me.rerere.rikkahub.ui.pages.chat

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.Conversation

internal fun Conversation.needsHistoryForRoute(target: Uuid?): Boolean =
    hasUnloadedCompressedNodes && target != null && target in compressionContextNodeIds &&
        messageNodes.none { it.id == target }

internal const val HISTORY_PAGE_SIZE = 64

internal fun List<Uuid>.historyPage(anchor: Uuid?, direction: Int = 0): List<Uuid> {
    val index = if (anchor == null) lastIndex else indexOf(anchor)
    if (index < 0) return emptyList()
    val offset = when {
        anchor == null || direction < 0 -> HISTORY_PAGE_SIZE - 1
        direction > 0 -> 0
        else -> HISTORY_PAGE_SIZE / 2
    }
    val start = (index - offset).coerceAtLeast(0)
    return subList(start, minOf(size, index + HISTORY_PAGE_SIZE - offset))
}
