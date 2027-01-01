package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.mcp.mcpTaskRecord
import me.rerere.rikkahub.data.mcp.finishedBefore
import me.rerere.rikkahub.data.mcp.mcpTaskReplyCounts
import me.rerere.rikkahub.data.mcp.mcpTaskReplySource
import me.rerere.rikkahub.data.mcp.promptProgress
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.voice.isStandaloneVoiceCallRecord
import me.rerere.rikkahub.data.voice.voiceCallRecord
import me.rerere.rikkahub.data.voice.voiceCallRecordNodeIdsFullyCoveredBy
import me.rerere.rikkahub.data.voice.withCallSummaryLabel

internal data class ConversationCompressionSelection(
    val nodes: List<MessageNode>,
    val messages: List<UIMessage>,
)

internal fun Conversation.selectCompressionHistory(
    keepRecentMessages: Int,
    includeVisible: Boolean,
    taskCutoff: UIMessage? = null,
): ConversationCompressionSelection {
    val archived = activeCompressedMessageNodeIds
    val visible = generationNodeIndices().map { messageNodes[it] }.toList()
    val candidates = compressionCandidates(visible, keepRecentMessages, includeVisible)
        .mapTo(mutableSetOf()) { it.id }
    // Cards between the last selected turn and the first retained turn belong to the older prefix.
    val retained = visible.firstOrNull { it.id !in candidates }
    val prefix = if (includeVisible && retained != null) messageNodes.takeWhile { it.id != retained.id } else emptyList()
    val prefixIds = prefix.mapTo(mutableSetOf()) { it.id }
    // An active card is updated in place. Archive it on the first compression after it closes.
    prefix.filter { node ->
        val task = node.currentMessage.mcpTaskRecord()
        node.id !in archived && task != null && !task.active &&
            (taskCutoff == null || task.finishedBefore(taskCutoff))
    }.mapTo(candidates) { it.id }
    val cards = messageNodes.filter { it.currentMessage.isStandaloneVoiceCallRecord() }
    val transcriptIds = cards.flatMapTo(mutableSetOf()) { it.currentMessage.voiceCallRecord()!!.messageIds }
    val summaryCards = cards.filter { node ->
        (node.id in candidates || (node.id in prefixIds && node.id !in archived)) &&
            !node.currentMessage.voiceCallRecord()!!.summary.isNullOrBlank()
    }
    val replaced = summaryCards.flatMapTo(mutableSetOf()) { it.currentMessage.voiceCallRecord()!!.messageIds }
    candidates.addAll(summaryCards.map { it.id })
    // A branch may have selected a different message at the same node. Never archive that alternative.
    messageNodes.filter { it.id in prefixIds && it.currentMessage.id.toString() in replaced }
        .forEach { candidates.add(it.id) }
    val coveredCards = voiceCallRecordNodeIdsFullyCoveredBy(archived + candidates)
    cards.filter { it.id !in archived && it.id in coveredCards && it.currentMessage.voiceCallRecord()!!.summary.isNullOrBlank() }
        .forEach { candidates.add(it.id) }

    val nodes = messageNodes.filter { it.id in candidates && it.id !in compressedMessageNodeIds }
    val counts by lazy { mcpTaskReplyCounts() }
    val messages = nodes.mapNotNull { node ->
        val message = node.currentMessage
        val task = message.mcpTaskRecord()
        when {
            message.mcpTaskReplySource() != null -> null
            task != null -> {
                val progress = task.promptProgress { counts }.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                message.copy(parts = listOf(UIMessagePart.Text("[后台任务摘要]\n$progress")), annotations = emptyList())
            }
            message.isStandaloneVoiceCallRecord() -> {
                val summary = message.voiceCallRecord()?.summary?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                message.copy(parts = listOf(UIMessagePart.Text(summary.withCallSummaryLabel("[语音通话摘要]"))))
            }
            message.id.toString() in replaced -> null
            else -> message.forConversationCompression(message.id.toString() in transcriptIds)
        }
    }
    return ConversationCompressionSelection(nodes, messages)
}
