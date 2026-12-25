package me.rerere.rikkahub.data.model

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.service.stickerMarker
import kotlin.uuid.Uuid

private fun UIMessage.visibleQuoteBody(render: (String) -> String = { it }): String? {
    if (role != MessageRole.USER && role != MessageRole.ASSISTANT) return null
    return parts.filterIsInstance<UIMessagePart.Text>()
        .map { render(it.text) }
        .filter { it.isNotBlank() }
        .joinToString("\n")
        .takeIf { it.isNotBlank() }
}

private fun UIMessage.visibleUserQuoteBody(render: (String) -> String): String? {
    val stickers = annotations.filterIsInstance<UIMessageAnnotation.Sticker>().associateBy { it.ordinal }
    if (stickers.isEmpty()) return visibleQuoteBody(render)
    if (role != MessageRole.USER && role != MessageRole.ASSISTANT) return null

    // Only the marker with the same ordinal and label is actually displayed as a sticker.
    var ordinal = 0
    return parts.filterIsInstance<UIMessagePart.Text>().map { part ->
        var cursor = 0
        val body = StringBuilder()
        for (marker in stickerMarker.findAll(part.text)) {
            val sticker = stickers[ordinal++] ?: continue
            if (sticker.label != marker.value) continue
            if (cursor < marker.range.first) body.append(render(part.text.substring(cursor, marker.range.first)))
            body.append("表情 · ").append(marker.groupValues[1].trim())
            cursor = marker.range.last + 1
        }
        if (cursor < part.text.length) body.append(render(part.text.substring(cursor)))
        body.toString()
    }.filter { it.isNotBlank() }.joinToString("\n").takeIf { it.isNotBlank() }
}

private fun Conversation.snapshot(node: MessageNode, body: String, excerpt: String? = null) =
    MessageQuote(
        sourceConversationId = id,
        sourceNodeId = node.id,
        sourceMessageId = node.currentMessage.id,
        sourceRole = node.currentMessage.role,
        bodySnapshot = body,
        excerpt = excerpt,
        sourceCreatedAt = node.currentMessage.createdAt.toString(),
    )

fun Conversation.buildUserQuote(
    nodeId: Uuid,
    messageId: Uuid,
    segmentText: String? = null,
    render: (String) -> String = { it },
): MessageQuote? {
    val node = messageNodes.firstOrNull { it.id == nodeId } ?: return null
    if (node.currentMessage.id != messageId) return null
    val body = node.currentMessage.visibleUserQuoteBody(render) ?: return null
    return snapshot(node, (segmentText ?: body).takeIf { it.isNotBlank() } ?: return null)
}

private val whitespace = Regex("[\\s\\p{Z}]+")
private val punctuation = Regex("[\\p{P}\\s\\p{Z}]+")
private fun String.normalized() = trim().replace(whitespace, " ")

fun resolveAiQuote(excerpt: String, historyMessages: List<UIMessage>, conversation: Conversation): MessageQuote {
    val exact = excerpt.normalized()
    val fuzzy = exact.replace(punctuation, "")
    val visibleNodes = conversation.messageNodes.asSequence()
        .filterNot { it.id in conversation.compressedMessageNodeIds }
        .associateBy { it.currentMessage.id }
    var fallback: MessageQuote? = null
    for (message in historyMessages.asReversed()) {
        val node = visibleNodes[message.id] ?: continue
        // A repeated ID must never link a different branch's text to this node.
        val body = node.currentMessage.visibleQuoteBody() ?: continue
        if (message !== node.currentMessage && message.visibleQuoteBody() != body) continue
        val normalized = body.normalized()
        if (exact.isNotEmpty() && exact in normalized) return conversation.snapshot(node, body, excerpt)
        if (fallback == null && fuzzy.isNotEmpty() && fuzzy in normalized.replace(punctuation, "")) {
            fallback = conversation.snapshot(node, body, excerpt)
        }
    }
    return fallback ?: MessageQuote(bodySnapshot = excerpt, excerpt = excerpt)
}
