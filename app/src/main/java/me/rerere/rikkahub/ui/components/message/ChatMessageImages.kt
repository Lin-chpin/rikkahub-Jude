package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart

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
