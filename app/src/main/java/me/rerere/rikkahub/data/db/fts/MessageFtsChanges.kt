package me.rerere.rikkahub.data.db.fts

import kotlinx.serialization.Serializable

internal const val MESSAGE_FTS_DELETE_BATCH_SIZE = 500

@Serializable
internal data class MessageFtsChanges(
    val added: Set<String> = emptySet(),
    val touched: Set<String> = emptySet(),
) {
    val isEmpty: Boolean get() = added.isEmpty() && touched.isEmpty()

    fun merge(newer: MessageFtsChanges): MessageFtsChanges {
        val allTouched = touched + newer.touched
        return MessageFtsChanges(added = (added + newer.added) - allTouched, touched = allTouched)
    }

    fun replaceConversation(currentNodeCount: Int): Boolean =
        touched.size > MESSAGE_FTS_DELETE_BATCH_SIZE && touched.size.toLong() * 2 >= currentNodeCount
}
