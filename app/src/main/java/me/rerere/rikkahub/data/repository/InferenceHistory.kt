package me.rerere.rikkahub.data.repository

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeMetaRow
import me.rerere.rikkahub.data.mcp.isStandaloneMcpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskRecord
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.voice.isStandaloneVoiceCallRecord
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

internal class HistoryReadStats {
    var fullLoads = 0
    var rows = 0
    var dbNanos = 0L
    var decodeNanos = 0L
}

internal data class PollingState(
    val assistantId: Uuid,
    val canReceive: Boolean,
    val record: McpTaskRecord?,
)

internal fun selectedMessage(json: String, index: Int): UIMessage? {
    val messages = JsonInstant.decodeFromString<List<UIMessage>>(json)
    return if (messages.isEmpty()) null else messages[index]
}

private fun UIMessage.isChatTurn() = !isStandaloneVoiceCallRecord() && !isStandaloneMcpTaskRecord()

internal fun UIMessage?.allowsPollingReply() =
    this == null || (role != MessageRole.USER && getTools().none { !it.isExecuted })

internal suspend fun MessageNodeDAO.readPollingState(
    id: String,
    owner: Uuid,
    taskId: String,
): PollingState {
    val card = taskNode(id, taskId)?.let {
        checkNotNull(selectedMessage(it.messages, it.selectIndex)?.mcpTaskRecord()).also { record ->
            check(record.taskId == taskId)
        }
    }
    return PollingState(owner, lastChatMessage(id) { true }.allowsPollingReply(), card)
}

// The newest row may be a ledger or a call record. Page backwards inside the caller's
// read transaction so a concurrent append cannot shift an offset between pages.
internal suspend fun MessageNodeDAO.lastChatMessage(id: String, matches: (UIMessage) -> Boolean): UIMessage? {
    var offset = 0
    while (true) {
        val limit = if (offset == 0) 1 else 8
        val rows = latestNodes(id, limit, offset)
        for (row in rows) {
            val selected = selectedMessage(row.messages, row.selectIndex) ?: continue
            if (selected.isChatTurn() && matches(selected)) return selected
        }
        if (rows.size < limit) return null
        offset += rows.size
    }
}

internal fun Conversation.lastMessageForDelivery(): UIMessage? {
    for (index in messageNodes.indices.reversed()) {
        if (hasUnloadedCompressedNodes && index < unloadedTailPosition && unloadedLastTurn != null) {
            return unloadedLastTurn
        }
        val message = messageNodes[index].currentMessage
        if (message.isChatTurn()) return message
    }
    return unloadedLastTurn.takeIf { hasUnloadedCompressedNodes }
}

internal data class VisibleHistory(
    val rows: List<MessageNodeMetaRow>,
    val archivedReplies: List<Pair<Int, String>>,
    val positions: List<Int>,
)

// Positions are measured in visible nodes, including gaps between interleaved task cards.
// This also lets a regeneration count only replies preceding its cutoff.
internal fun visibleHistory(meta: List<MessageNodeMetaRow>, compressed: Set<Uuid>): VisibleHistory? {
    val rows = mutableListOf<MessageNodeMetaRow>()
    val replies = mutableListOf<Pair<Int, String>>()
    val positions = mutableListOf<Int>()
    for ((index, row) in meta.withIndex()) {
        // A deleted visible row leaves a SQL index hole, not an archived turn.
        if (row.nodeIndex < 0 || (index > 0 && row.nodeIndex <= meta[index - 1].nodeIndex)) return null
        if (Uuid.parseOrNull(row.id) in compressed) {
            row.replyTaskId?.let { replies.add(rows.size to it) }
        } else {
            rows.add(row)
            positions.add(index)
        }
    }
    if (meta.size - rows.size != compressed.size) return null
    return VisibleHistory(rows, replies, positions)
}

internal suspend fun hiddenLastTurn(
    visible: List<MessageNode>,
    indices: List<Int>,
    size: Int,
    readTail: suspend () -> UIMessage?,
): UIMessage? {
    val last = visible.indexOfLast { it.currentMessage.isChatTurn() }
    if (last >= 0 && size - indices[last] == visible.size - last) return null
    val actual = readTail() ?: return null
    return actual.takeUnless { last >= 0 && visible[last].currentMessage.id == it.id }
}
