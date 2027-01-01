package me.rerere.rikkahub.ui.pages.chat

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.buildUserQuote
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.service.stickerMarker
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.voice.chatVoiceReply
import me.rerere.rikkahub.data.mcp.isStandaloneMcpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskReplySource
import me.rerere.rikkahub.data.voice.voiceCallRecord
import me.rerere.rikkahub.data.voice.withEditedChatVoiceReplySegments
import kotlin.uuid.Uuid

internal data class ChatMessageDisplayItem(
    val node: MessageNode,
    val sourceNodes: List<MessageNode>,
    val showActions: Boolean,
    val showGenerationSpeed: Boolean,
    val pollingGroup: Boolean = false,
)

internal fun List<ChatMessageDisplayItem>.indexOfChatNode(nodeId: Uuid): Int =
    indexOfFirst { item -> item.sourceNodes.any { it.id == nodeId } }

internal fun ChatMessageDisplayItem.pollingQuote(
    conversation: Conversation,
    origin: MessageNode,
    render: (String) -> String = { it },
): MessageQuote? {
    if (!pollingGroup || sourceNodes.none { it.id == origin.id }) return null
    return conversation.buildUserQuote(origin.id, origin.currentMessage.id, render = render)
}

// A grouped row borrows its first node ID and last message ID. Only real pairs can be located.
internal fun ChatMessageDisplayItem.buildQuote(
    conversation: Conversation,
    segment: String?,
    render: (String) -> String = { it },
): MessageQuote? {
    if (pollingGroup) return null
    if (sourceNodes.size == 1) return conversation.buildUserQuote(node.id, node.currentMessage.id, segment, render)
    val sources = sourceNodes.mapNotNull { source ->
        conversation.buildUserQuote(source.id, source.currentMessage.id, render = render)
    }
    val target = sources.lastOrNull { segment == null || segment in it.bodySnapshot }
        ?: sources.lastOrNull() ?: return null
    return target.copy(bodySnapshot = segment ?: sources.joinToString("\n\n") { it.bodySnapshot })
}

internal fun List<MessageNode>.groupAssistantToolContinuations(
    groupPolling: Boolean = true,
    gapsBefore: Set<Uuid> = emptySet(),
): List<ChatMessageDisplayItem> {
    val result = mutableListOf<ChatMessageDisplayItem>()
    var index = 0
    while (index < size) {
        val firstNode = this[index]
        val firstMessage = firstNode.currentMessage
        val taskId = firstMessage.mcpTaskReplySource()?.taskId
        if (groupPolling && taskId != null) {
            val start = index++
            while (index < size && this[index].id !in gapsBefore &&
                this[index].currentMessage.mcpTaskReplySource()?.taskId == taskId
            ) index++
            // Keep the first row key stable as new replies arrive. Actions always target a real source.
            result += ChatMessageDisplayItem(
                firstNode, subList(start, index).toList(),
                showActions = false, showGenerationSpeed = false, pollingGroup = true,
            )
            continue
        }
        if (!firstMessage.hasAssistantToolStep()) {
            result += ChatMessageDisplayItem(
                firstNode,
                listOf(firstNode),
                showActions = true,
                showGenerationSpeed = true,
            )
            index++
            continue
        }

        val continuationNodes = mutableListOf(firstNode)
        index++
        while (index < size) {
            val candidate = this[index]
            val message = candidate.currentMessage
            if (candidate.id in gapsBefore || !message.canContinueToolTurn(firstMessage.modelId)) break
            continuationNodes += candidate
            index++
            if (!message.hasAssistantToolStep()) break
        }

        if (continuationNodes.size == 1) {
            result += ChatMessageDisplayItem(
                firstNode,
                continuationNodes,
                showActions = true,
                showGenerationSpeed = true,
            )
        } else {
            val lastNode = continuationNodes.last()
            val lastMessage = lastNode.currentMessage
            val messages = continuationNodes.map { it.currentMessage }
            val combinedMessage = lastMessage.copy(
                quote = messages.firstNotNullOfOrNull { it.quote },
                parts = messages.flatMap { message ->
                    message.parts.filterNot { part ->
                        part is UIMessagePart.Text && part.text.isBlank()
                    }
                },
                annotations = messages.groupedAnnotations(),
                createdAt = firstMessage.createdAt,
                finishedAt = lastMessage.finishedAt,
                usage = messages.aggregateUsage(),
            )
            val displayMessages = lastNode.messages.mapIndexed { msgIndex, message ->
                if (msgIndex == lastNode.selectIndex) combinedMessage else message
            }
            val displayNode = lastNode.copy(
                id = firstNode.id,
                messages = displayMessages,
                isFavorite = continuationNodes.any { it.isFavorite },
            )
            val hasFinalReply = !lastMessage.isToolOnlyAssistantMessage()
            result += ChatMessageDisplayItem(
                displayNode,
                continuationNodes,
                showActions = hasFinalReply,
                showGenerationSpeed = hasFinalReply,
            )
        }
    }
    return result
}

private fun List<UIMessage>.groupedAnnotations(): List<UIMessageAnnotation> {
    if (none { message -> message.annotations.any { it is UIMessageAnnotation.Sticker } }) {
        return flatMap { it.annotations }.distinct()
    }
    // 合并后的序号按所有文本标签计算，未匹配到图片的标签也占一个位置。
    var offset = 0
    return flatMap { message ->
        val adjusted = message.annotations.map {
            if (it is UIMessageAnnotation.Sticker) it.copy(ordinal = offset + it.ordinal) else it
        }
        offset += message.parts.filterIsInstance<UIMessagePart.Text>().sumOf { stickerMarker.findAll(it.text).count() }
        adjusted
    }.distinct()
}

private fun List<UIMessage>.aggregateUsage(): TokenUsage? {
    if (any { it.usage == null }) return null
    val usages = mapNotNull { it.usage }
    val currentStepUsage = usages.last()
    return TokenUsage(
        promptTokens = currentStepUsage.promptTokens,
        promptTokensReported = currentStepUsage.promptTokensReported,
        completionTokens = usages.sumOf { it.completionTokens },
        cachedTokens = currentStepUsage.cachedTokens,
        cachedTokensReported = currentStepUsage.cachedTokensReported,
        totalTokens = usages.sumOf { usage ->
            usage.totalTokens.takeIf { it > 0 } ?: usage.promptTokens + usage.completionTokens
        },
    )
}

internal fun UIMessage.hasAssistantToolStep(): Boolean =
    role == MessageRole.ASSISTANT &&
        modelId != null &&
        mcpTaskReplySource() == null &&
        !isHeartbeatProactiveMessage() &&
        !isStandaloneMcpTaskRecord() &&
        voiceCallRecord() == null &&
        parts.any { it is UIMessagePart.Tool }

internal fun UIMessage.canContinueToolTurn(expectedModelId: kotlin.uuid.Uuid?): Boolean =
    role == MessageRole.ASSISTANT &&
        modelId == expectedModelId &&
        annotations.none { it is UIMessageAnnotation.McpTaskReplySource } &&
        !isHeartbeatProactiveMessage() &&
        !isStandaloneMcpTaskRecord() &&
        voiceCallRecord() == null

private fun UIMessage.isHeartbeatProactiveMessage(): Boolean =
    parts.any { part ->
        part is UIMessagePart.Text && part.metadata?.get("heartbeat_proactive") == JsonPrimitive(true)
    }

private fun UIMessage.isToolOnlyAssistantMessage(): Boolean =
    role == MessageRole.ASSISTANT &&
        modelId != null &&
        parts.any { it is UIMessagePart.Tool } &&
        parts.all { part ->
            when (part) {
                is UIMessagePart.Tool, is UIMessagePart.Reasoning -> true
                is UIMessagePart.Text -> part.text.isBlank()
                else -> false
            }
        }

// A detached page can be older than the live node. Only apply a selection or a new edit,
// never replace the stored variants, translations or favorite state with the display snapshot.
internal fun MessageNode.applyDisplayedUpdate(update: MessageNode): MessageNode {
    val selected = update.messages.getOrNull(update.selectIndex) ?: return this
    val index = messages.indexOfFirst { it.id == selected.id }
    if (index >= 0) return copy(selectIndex = index)
    if (update.messages.size != messages.size + 1 || update.selectIndex != messages.size ||
        messages.indices.any { messages[it].id != update.messages[it].id }
    ) return this
    return copy(messages = messages + selected, selectIndex = messages.size)
}

internal fun resolveGroupedNodeUpdate(
    sourceNodes: List<MessageNode>,
    updatedDisplayNode: MessageNode,
): MessageNode {
    if (sourceNodes.size <= 1) return updatedDisplayNode
    val targetNode = sourceNodes.last()
    if (updatedDisplayNode.messages.size <= targetNode.messages.size) {
        return targetNode.copy(selectIndex = updatedDisplayNode.selectIndex)
    }
    val editedDisplayMessage = updatedDisplayNode.messages.last()
    val editedSegments = editedDisplayMessage.chatVoiceReply()?.segments
    val editedTargetMessage = if (editedSegments != null && targetNode.currentMessage.chatVoiceReply() != null) {
        targetNode.currentMessage
            .withEditedChatVoiceReplySegments(editedSegments)
            .copy(id = editedDisplayMessage.id)
    } else {
        editedDisplayMessage.copy(
            annotations = editedDisplayMessage.annotations.filterNot { it is UIMessageAnnotation.Sticker } +
                targetNode.currentMessage.annotations.filterIsInstance<UIMessageAnnotation.Sticker>()
        )
    }
    return targetNode.copy(
        messages = targetNode.messages + editedTargetMessage,
        selectIndex = updatedDisplayNode.selectIndex,
    )
}

internal fun resolveGroupedFavoriteTarget(sourceNodes: List<MessageNode>): MessageNode =
    sourceNodes.firstOrNull { it.isFavorite } ?: sourceNodes.last()
