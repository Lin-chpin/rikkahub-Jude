package me.rerere.rikkahub.ui.pages.chat

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.Conversation

internal fun Conversation.needsHistoryForRoute(target: Uuid?): Boolean =
    hasUnloadedCompressedNodes && target != null && target in compressionContextNodeIds

internal enum class HistoryToggleAction { LOAD, SCROLL_TO_LATEST, NONE }

// Only an explicit eye tap owns the scroll. Search and favorite navigation own their target.
internal fun historyToggleAction(
    pending: Boolean, expanded: Boolean, hasUnloadedNodes: Boolean, navigating: Boolean,
): HistoryToggleAction = when {
    expanded && hasUnloadedNodes -> HistoryToggleAction.LOAD
    !pending || navigating -> HistoryToggleAction.NONE
    else -> HistoryToggleAction.SCROLL_TO_LATEST
}
