package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.resolveAiQuote

private const val OPEN = "<quote>"
private const val CLOSE = "</quote>"
private const val MAX_LEADING_SPACE = 16
private const val MAX_EXCERPT = 220
private val blankLine = Regex("\\r?\\n[ \\t]*\\r?\\n")

object MessageQuoteOutputTransformer : OutputMessageTransformer {
    override suspend fun visualTransform(ctx: TransformerContext, messages: List<UIMessage>) =
        ctx.quoteStream?.project(messages) ?: messages

    override suspend fun onGenerationFinish(ctx: TransformerContext, messages: List<UIMessage>) =
        ctx.quoteStream?.project(messages, final = true) ?: messages
}

// Each generation step has its own visible window. Resolve once even when the reply streams in many chunks.
class MessageQuoteStream internal constructor(
    private val conversation: Conversation,
    private val history: List<UIMessage>,
    private val onPendingQuote: (List<UIMessage>?) -> Unit,
) {
    internal var finishing = false
    internal var resolveImage: ((String) -> MessageQuote?)? = null
    private var resolved: MessageQuote? = null
    private var pending = false

    internal fun project(messages: List<UIMessage>, final: Boolean = finishing): List<UIMessage> {
        if (pending) {
            onPendingQuote(null)
            pending = false
        }
        val message = messages.lastOrNull() ?: return messages
        if (message.role != MessageRole.ASSISTANT || message.quote != null) return messages
        val limit = OPEN.length + MAX_EXCERPT + CLOSE.length + 2 + MAX_LEADING_SPACE
        val start = buildString {
            for (part in message.parts) {
                if (part !is UIMessagePart.Text) continue
                append(part.text.take(limit - length))
                if (length == limit) break
            }
        }
        val prefix = start.trimStart()
        val leading = start.length - prefix.length
        if (leading > MAX_LEADING_SPACE || prefix.isEmpty() || (!prefix.startsWith(OPEN) && !OPEN.startsWith(prefix))) return messages
        val end = prefix.indexOf(CLOSE, OPEN.length)
        val quote: MessageQuote?
        var remove: Int
        if (end < 0) {
            val partialClose = (1 until CLOSE.length).lastOrNull { prefix.endsWith(CLOSE.take(it)) } ?: 0
            if (final || prefix.length - OPEN.length - partialClose > MAX_EXCERPT ||
                blankLine.containsMatchIn(prefix)) return messages
            // Keep the original for cancellation and transport errors, which bypass generation finish.
            pending = true
            onPendingQuote(messages)
            quote = null
            remove = prefix.length
        } else {
            val raw = prefix.substring(OPEN.length, end)
            if (raw.isBlank() || raw.length > MAX_EXCERPT || blankLine.containsMatchIn(raw)) return messages
            val excerpt = raw.trim()
            quote = if (excerpt.startsWith("image:")) {
                resolveImage?.invoke(excerpt.removePrefix("image:"))
            } else {
                resolved?.takeIf { it.excerpt == excerpt }
                    ?: resolveAiQuote(excerpt, history.filterNot { it.id == message.id }, conversation)
                        .also { resolved = it }
            }
            remove = end + CLOSE.length
            if (prefix.startsWith("\r\n", remove)) remove += 2
            else if (prefix.startsWith("\n", remove)) remove++
        }
        remove += leading
        val parts = message.parts.mapNotNull { part ->
            if (remove == 0 || part !is UIMessagePart.Text) return@mapNotNull part
            val count = minOf(part.text.length, remove)
            remove -= count
            if (count == part.text.length && part.metadata == null) null
            else part.copy(text = part.text.drop(count))
        }
        return messages.dropLast(1) + message.copy(parts = parts, quote = quote)
    }
}
