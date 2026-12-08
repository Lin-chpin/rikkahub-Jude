package me.rerere.rikkahub.data.repository

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant

internal data class MessageNodeSyncPlan(
    val inserts: List<MessageNodeEntity>,
    val updates: List<MessageNodeEntity>,
    val deletes: List<String>,
    val ftsNodeIds: Set<String>,
)

internal fun createMessageNodeSyncPlan(
    currentNodes: List<MessageNodeEntity>,
    updatedNodes: List<MessageNodeEntity>,
): MessageNodeSyncPlan {
    val currentById = currentNodes.associateBy(MessageNodeEntity::id)
    val updatedById = updatedNodes.associateBy(MessageNodeEntity::id)
    val inserts = updatedById.values.filter { it.id !in currentById }
    val updates = updatedById.values.mapNotNull { updated ->
        val current = currentById[updated.id] ?: return@mapNotNull null
        val storedMessages = if (sameMessages(current.messages, updated.messages)) current.messages else updated.messages
        val row = updated.copy(messages = storedMessages)
        row.takeUnless { it == current }
    }
    val deletes = currentById.keys.filter { it !in updatedById }
    val ftsNodeIds = buildSet {
        inserts.forEach { add(it.id) }
        updates.forEach { updated ->
            val current = currentById[updated.id]
            if (
                current == null ||
                current.messages != updated.messages ||
                current.conversationId != updated.conversationId
            ) {
                add(updated.id)
            }
        }
        addAll(deletes)
    }

    return MessageNodeSyncPlan(
        inserts = inserts,
        updates = updates,
        deletes = deletes,
        ftsNodeIds = ftsNodeIds,
    )
}

internal fun createMessageNodeSyncPlan(
    currentNodes: List<MessageNode>,
    updatedNodes: List<MessageNode>,
    toEntity: (index: Int, node: MessageNode) -> MessageNodeEntity,
): MessageNodeSyncPlan {
    if (currentNodes === updatedNodes) return MessageNodeSyncPlan(emptyList(), emptyList(), emptyList(), emptySet())
    if (currentNodes.size < updatedNodes.size && currentNodes == updatedNodes.subList(0, currentNodes.size)) {
        val inserts = updatedNodes.drop(currentNodes.size).mapIndexed { index, node ->
            toEntity(currentNodes.size + index, node)
        }
        return MessageNodeSyncPlan(inserts, emptyList(), emptyList(), inserts.mapTo(mutableSetOf(), MessageNodeEntity::id))
    }

    val currentById = currentNodes.withIndex().associateBy { it.value.id }
    val remainingIds = currentById.keys.toMutableSet()
    val inserts = mutableListOf<MessageNodeEntity>()
    val updates = mutableListOf<MessageNodeEntity>()
    val ftsNodeIds = mutableSetOf<String>()
    for ((index, node) in updatedNodes.withIndex()) {
        val current = currentById[node.id]
        remainingIds.remove(node.id)
        if (current == null) {
            val entity = toEntity(index, node)
            inserts += entity
            ftsNodeIds += entity.id
            continue
        }
        val messagesChanged = current.value.messages != node.messages
        if (current.index != index || current.value.selectIndex != node.selectIndex || messagesChanged) {
            val entity = toEntity(index, node)
            updates += entity
            if (messagesChanged) ftsNodeIds += entity.id
        }
    }
    val deletedIds = remainingIds.map { it.toString() }
    return MessageNodeSyncPlan(inserts, updates, deletedIds, ftsNodeIds + deletedIds)
}

private fun sameMessages(left: String, right: String): Boolean {
    if (left == right) return true
    // Persisted defaults, field order and unknown legacy fields can differ without a message edit.
    return try {
        JsonInstant.decodeFromString<List<UIMessage>>(left) == JsonInstant.decodeFromString<List<UIMessage>>(right)
    } catch (_: IllegalArgumentException) {
        false
    }
}
