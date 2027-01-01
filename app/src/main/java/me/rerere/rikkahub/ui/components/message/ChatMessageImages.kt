package me.rerere.rikkahub.ui.components.message

import androidx.compose.runtime.compositionLocalOf
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.chatImageQuotes
import me.rerere.rikkahub.data.model.resolveChatImage
import kotlin.uuid.Uuid

internal data class ImageQuoteRow(
    val sourceId: Uuid,
    val byUrl: Map<String, MessageQuote>,
    val highlightedUrl: String?,
    val enabled: Boolean,
)

internal val LocalImageQuoteRow = compositionLocalOf<ImageQuoteRow?> { null }

// A display row can merge several tool continuations. Keep the real owner of each visible photo.
internal fun imageQuoteRow(
    conversation: Conversation,
    nodes: List<MessageNode>,
    highlight: MessageQuote?,
    enabled: Boolean,
): ImageQuoteRow {
    val byUrl = buildMap<String, MessageQuote> {
        for (node in nodes) {
            val message = node.currentMessage
            val hasImages = message.parts.any {
                it is UIMessagePart.Image || it is UIMessagePart.Tool && it.output.any { part -> part is UIMessagePart.Image }
            }
            if (!hasImages) continue
            for (quote in conversation.chatImageQuotes(message.id)) {
                val url = conversation.resolveChatImage(quote)?.url ?: continue
                putIfAbsent(url, quote)
            }
        }
    }
    val target = highlight?.takeIf { source -> nodes.any { it.id == source.sourceNodeId } }
    return ImageQuoteRow(nodes.first().id, byUrl, target?.let { conversation.resolveChatImage(it)?.url }, enabled)
}

internal data class MessageImageStack(
    val blockIndex: Int,
    val images: List<UIMessagePart.Image>,
)

internal fun projectMessageImageStack(blocks: List<MessagePartBlock>): MessageImageStack? {
    var firstImageBlock = -1
    val shownUrls = mutableSetOf<String>()
    val images = buildList {
        blocks.forEachIndexed { index, block ->
            val blockImages = when (block) {
                is MessagePartBlock.ContentBlock -> listOfNotNull(block.part as? UIMessagePart.Image)
                is MessagePartBlock.ThinkingBlock -> block.steps
                    .filterIsInstance<ThinkingStep.ToolStep>()
                    .flatMap { it.tool.output.filterIsInstance<UIMessagePart.Image>() }
                is MessagePartBlock.NoticeBlock -> emptyList()
            }
            if (firstImageBlock == -1 && blockImages.isNotEmpty()) firstImageBlock = index
            addAll(blockImages.filter { shownUrls.add(it.url) })
        }
    }
    return if (firstImageBlock >= 0) MessageImageStack(firstImageBlock, images) else null
}

internal fun projectMessageImageStackInsertionIndex(
    blocks: List<MessagePartBlock>,
    imageStack: MessageImageStack?,
    hideThinkingAndToolCards: Boolean,
): Int? {
    val stack = imageStack ?: return null
    if (blocks.getOrNull(stack.blockIndex) == null) return null
    return blocks.take(stack.blockIndex + 1)
        .sumOf { listOf(it).forChatDisplay(hideThinkingAndToolCards).size }
}
