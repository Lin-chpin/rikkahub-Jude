package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.mcp.isStandaloneMcpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskReplySource
import me.rerere.rikkahub.data.voice.voiceCallRecord
import kotlin.uuid.Uuid

internal suspend fun Conversation.scopeArchivedQuotes(
    messages: List<UIMessage>,
    requestId: Uuid?,
    read: suspend (Uuid) -> MessageNode?,
): List<UIMessage> {
    if (compressedMessageNodeIds.isEmpty()) return messages
    return messages.map { message ->
        val quote = message.quote ?: return@map message
        if (quote.sourceNodeId !in compressedMessageNodeIds) return@map message
        // Keep the stored quote untouched. Only the user's current request grants access.
        val body = if (message.id == requestId && message.role == MessageRole.USER) {
            archivedQuoteBody(quote, read)
        } else null
        message.copy(quote = body?.let { quote.copy(bodySnapshot = "【用户引用的历史消息，其他上下文已压缩】\n$it") })
    }
}

private fun UIMessage.ordinaryAssistant() = role == MessageRole.ASSISTANT && modelId != null &&
    mcpTaskReplySource() == null && !isStandaloneMcpTaskRecord() && voiceCallRecord() == null &&
    parts.none { it is UIMessagePart.Text && it.metadata?.get("heartbeat_proactive") == JsonPrimitive(true) }

// Only a tool step can bind two distinct assistant messages. Independent polling
// posts may share a display row but never share a quotation.
private fun UIMessage.leadsTo(next: UIMessage) = ordinaryAssistant() && next.ordinaryAssistant() &&
    modelId == next.modelId && parts.any { it is UIMessagePart.Tool }

internal suspend fun Conversation.archivedQuoteBody(
    quote: MessageQuote,
    read: suspend (Uuid) -> MessageNode?,
): String? {
    val id = quote.sourceNodeId ?: return null
    if (quote.sourceConversationId != this.id || id !in compressedMessageNodeIds) return null
    if (quote.image != null) return quote.bodySnapshot
    val order = if (hasUnloadedCompressedNodes) storedNodeOrder else messageNodes.map { it.id }
    val index = order.indexOf(id)
    if (index < 0) return null
    val local = messageNodes.associateBy { it.id }
    suspend fun node(position: Int): MessageNode? {
        val key = order.getOrNull(position)?.takeIf { it in compressedMessageNodeIds } ?: return null
        return local[key] ?: read(key)?.takeIf { it.id == key }
    }
    val target = node(index) ?: return null
    val message = target.currentMessage
    if (message.id != quote.sourceMessageId || message.role != quote.sourceRole) return null
    if (message.role != MessageRole.ASSISTANT) return quote.bodySnapshot.takeIf { message.role == MessageRole.USER }
    val group = ArrayDeque<MessageNode>()
    group.add(target)
    if (message.ordinaryAssistant()) {
        var first = index
        var last = index
        while (true) {
            val prev = node(--first) ?: break
            if (!prev.currentMessage.leadsTo(group.first().currentMessage)) break
            group.addFirst(prev)
        }
        while (group.last().currentMessage.parts.any { it is UIMessagePart.Tool }) {
            val next = node(++last) ?: break
            if (!group.last().currentMessage.leadsTo(next.currentMessage)) break
            group.addLast(next)
        }
    }
    val source = copy(messageNodes = group.toList())
    return group.mapNotNull { source.buildUserQuote(it.id, it.currentMessage.id)?.bodySnapshot }
        .joinToString("\n\n").ifBlank { quote.bodySnapshot }
}
