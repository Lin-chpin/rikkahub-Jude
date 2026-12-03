package me.rerere.rikkahub

import androidx.navigation3.runtime.NavKey
import kotlin.uuid.Uuid

internal data class MomentsNotificationRoute(val conversationId: Uuid, val scopeId: Uuid?) {
    fun chatScreen() = Screen.Chat(
        id = conversationId.toString(),
        initialAssistantId = scopeId?.toString(),
    )

    fun navigate(backStack: MutableList<NavKey>) {
        val targetId = conversationId.toString()
        val targetIndex = backStack.indexOfLast {
            (it as? Screen.Chat)?.id == targetId
        }
        if (targetIndex == -1) {
            backStack.add(chatScreen())
        } else {
            // Keep the existing chat entry and input draft when opening its timeline.
            repeat(backStack.lastIndex - targetIndex) { backStack.removeLastOrNull() }
        }
    }

    companion object {
        fun parse(conversationId: String?, scopeId: String?): MomentsNotificationRoute? {
            val scope = scopeId?.let(Uuid::parseOrNull)
            val conversation = conversationId?.let(Uuid::parseOrNull)
                ?: scope?.let { Uuid.random() }
                ?: return null
            return MomentsNotificationRoute(conversation, scope)
        }
    }
}
