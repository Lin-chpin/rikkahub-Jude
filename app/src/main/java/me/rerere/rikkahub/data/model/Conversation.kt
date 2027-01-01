package me.rerere.rikkahub.data.model

import android.net.Uri
import androidx.core.net.toUri
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.util.InstantSerializer
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import java.time.Instant
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.mcp.isStandaloneMcpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskRecord
import me.rerere.rikkahub.data.mcp.finishedBefore
import me.rerere.rikkahub.data.mcp.mcpTaskReplySource
import me.rerere.rikkahub.data.voice.isStandaloneVoiceCallRecord
import me.rerere.rikkahub.data.voice.voiceCallRecord
import me.rerere.rikkahub.data.voice.voiceCallSummaryRecordsForGeneration

@Serializable
data class Conversation(
    val id: Uuid = Uuid.random(),
    val assistantId: Uuid,
    val title: String = "",
    val messageNodes: List<MessageNode>,
    val chatSuggestions: List<String> = emptyList(),
    val isPinned: Boolean = false,
    @Serializable(with = InstantSerializer::class)
    val createAt: Instant = Instant.now(),
    @Serializable(with = InstantSerializer::class)
    val updateAt: Instant = Instant.now(),
    val customSystemPrompt: String? = null,
    val modeInjectionIds: Set<Uuid> = emptySet(),
    val lorebookIds: Set<Uuid> = emptySet(),
    val compressedSummary: String? = null,
    val compressedMessageNodeIds: Set<Uuid> = emptySet(),
    val autoCompressConfig: AutoCompressConfig? = null,
    @Transient
    val newConversation: Boolean = false,
    val compressedSummaryStateJson: String? = null,
    val compressionTimeMode: CompressionTimeMode = CompressionTimeMode.REAL_TIME,
    val compressionTimeModeConfirmed: Boolean = true,
    val compressionUndoSnapshot: CompressionUndoSnapshot? = null,
    @Transient
    val hasUnloadedCompressedNodes: Boolean = false,
    @Transient
    val unloadedCompressedNodeCount: Int = 0,
    @Transient
    val unloadedGapsBefore: Set<Uuid> = emptySet(),
    @Transient
    val unloadedReplyPositions: List<Pair<Int, String>> = emptyList(),
    @Transient
    val storedNodeOrder: List<Uuid> = emptyList(),
    @Transient
    val unloadedTailPosition: Int = 0,
    @Transient
    val unloadedLastTurn: UIMessage? = null,
) {
    val files: List<Uri>
        get() {
            val messages = messageNodes.flatMap { it.messages }
            val partFiles = messages
                .flatMap { it.parts }
                .collectAllParts()
                .mapNotNull { it.fileUri() }
            val ttsFiles = messages
                .flatMap { it.annotations }
                .filterIsInstance<UIMessageAnnotation.TtsAudio>()
                .map { it.audioUri.toUri() }
            val chatVoiceFiles = messages
                .flatMap { it.annotations }
                .filterIsInstance<UIMessageAnnotation.ChatVoiceReply>()
                .flatMap { reply -> reply.segments }
                .flatMap { segment -> segment.audioSegments }
                .map { it.audioUri.toUri() }
            val voiceCallFiles = messages
                .flatMap { it.annotations }
                .filterIsInstance<UIMessageAnnotation.VoiceCallRecord>()
                .flatMap { record -> record.audioSegments + record.audioSegmentsByMessageId.values.flatten() }
                .map { it.audioUri.toUri() }
            val voiceCallImageFiles = messages
                .flatMap { it.annotations }
                .filterIsInstance<UIMessageAnnotation.VoiceCallImageAttachment>()
                .map { it.uri.toUri() }
            return (partFiles + ttsFiles + chatVoiceFiles + voiceCallFiles + voiceCallImageFiles).distinct()
        }

    /**
     *  当前选中的 message
     */
    val currentMessages
        get(): List<UIMessage> {
            return messageNodes
                .filterNot { it.currentMessage.isStandaloneVoiceCallRecord() || it.currentMessage.isStandaloneMcpTaskRecord() }
                .map { node -> node.currentMessage }
        }

    val visibleMessageNodes: List<MessageNode>
        get() {
            val activeIds = activeCompressedMessageNodeIds
            return if (activeIds.isEmpty()) {
                messageNodes
            } else {
                messageNodes.filterNot { it.id in activeIds }
            }
        }

    val hasCompressedMessages: Boolean
        get() = hasUnloadedCompressedNodes || activeCompressedMessageNodeIds.isNotEmpty()

    // A hidden turn still separates two runs of replies from the same task.
    internal fun gapsBeforeVisibleNodes(showCompressed: Boolean): Set<Uuid> {
        if (hasUnloadedCompressedNodes) return unloadedGapsBefore
        if (showCompressed || compressedMessageNodeIds.isEmpty()) return emptySet()
        val hidden = activeCompressedMessageNodeIds
        return buildSet {
            for (index in 1 until messageNodes.size) {
                if (messageNodes[index - 1].id in hidden && messageNodes[index].id !in hidden) {
                    add(messageNodes[index].id)
                }
            }
        }
    }

    // Usage stamps must not change when the same archived rows are loaded into memory.
    internal val compressionContextNodeIds: Set<Uuid>
        get() = if (hasUnloadedCompressedNodes) compressedMessageNodeIds else activeCompressedMessageNodeIds

    val activeCompressedMessageNodeIds: Set<Uuid>
        get() {
            if (hasUnloadedCompressedNodes && unloadedCompressedNodeCount == compressedMessageNodeIds.size) {
                return emptySet()
            }
            if (messageNodes.isEmpty() || compressedMessageNodeIds.isEmpty()) {
                return emptySet()
            }
            val existingNodeIds = messageNodes.mapTo(mutableSetOf()) { it.id }
            return compressedMessageNodeIds.filterTo(mutableSetOf()) { it in existingNodeIds }
        }

    fun normalizeCompressionState(): Conversation {
        if (hasUnloadedCompressedNodes) return this
        val activeIds = activeCompressedMessageNodeIds
        return if (activeIds == compressedMessageNodeIds) {
            this
        } else {
            copy(compressedMessageNodeIds = activeIds)
        }
    }

    internal fun repairInvalidMessageNodes(): Conversation {
        var repaired: MutableList<MessageNode>? = null
        for ((index, node) in messageNodes.withIndex()) {
            val valid = node.repairSelectionAndTools()
            if (valid !== node && repaired == null) {
                repaired = ArrayList<MessageNode>(messageNodes.size).apply {
                    addAll(messageNodes.subList(0, index))
                }
            }
            if (valid != null) repaired?.add(valid)
        }
        return repaired?.let { copy(messageNodes = it).normalizeCompressionState() } ?: this
    }

    fun compressionCandidates(
        visibleCandidates: List<MessageNode>,
        keepRecentMessages: Int,
        includeVisibleCandidates: Boolean,
    ): List<MessageNode> {
        val olderVisibleCandidates = if (includeVisibleCandidates) {
            val retainedStart = (visibleCandidates.size - keepRecentMessages.coerceAtLeast(1)).coerceAtLeast(0)
            // 保留数量是下限；把切点退回用户轮次开头，避免拆开工具调用及其续轮。
            val userTurnStart = visibleCandidates.take(retainedStart + 1)
                .indexOfLast { it.currentMessage.role == MessageRole.USER }
            visibleCandidates.take(userTurnStart.coerceAtLeast(0))
        } else {
            emptyList()
        }
        return olderVisibleCandidates.filterNot { it.id in compressedMessageNodeIds }
    }

    /**
     * Applies an asynchronous compression result only while its summary base is still current.
     * New messages may be appended during compression, but another compression or summary edit wins.
     */
    fun withCompressionResultIfBaseUnchanged(
        expectedSummary: String?,
        expectedCompressedNodeIds: Set<Uuid>,
        newSummary: String?,
        nodeIdsToCompress: Set<Uuid>,
        newAutoCompressConfig: AutoCompressConfig?,
        expectedMessages: Map<Uuid, UIMessage> = emptyMap(),
        expectedSummaryStateJson: String? = null,
        newSummaryStateJson: String? = null,
        expectedTimeMode: CompressionTimeMode? = null,
    ): Conversation? {
        if (compressionUndoSnapshot?.memoryRollbackPending == true) return null
        if (newSummary.isNullOrBlank() || (expectedTimeMode != null && compressionTimeMode != expectedTimeMode)) return null

        val normalized = normalizeCompressionState()
        if (
            normalized.compressedSummary != expectedSummary ||
            normalized.compressedSummaryStateJson != expectedSummaryStateJson ||
            normalized.compressionContextNodeIds != expectedCompressedNodeIds
        ) {
            return null
        }

        // Part edits can invalidate an in-flight summary without changing node or message IDs.
        if (expectedMessages.isNotEmpty()) {
            val currentById = normalized.messageNodes.associateBy { it.id }
            if (expectedMessages.any { (nodeId, expected) ->
                    val node = currentById[nodeId]
                    val current = node?.messages?.getOrNull(node.selectIndex)
                    current == null || current.id != expected.id || current.parts != expected.parts ||
                        current.mcpTaskRecord() != expected.mcpTaskRecord() ||
                        current.voiceCallRecord()?.summary != expected.voiceCallRecord()?.summary ||
                        current.voiceCallRecord()?.messageIds != expected.voiceCallRecord()?.messageIds
                }
            ) return null
        }

        val existingNodeIds = normalized.messageNodes.mapTo(mutableSetOf()) { it.id }
        val applicableNodeIds = nodeIdsToCompress.filterTo(mutableSetOf()) { it in existingNodeIds }
        if (applicableNodeIds.isEmpty()) return null

        return normalized.copy(
            compressedSummary = newSummary,
            compressedSummaryStateJson = newSummaryStateJson,
            compressedMessageNodeIds = normalized.compressionContextNodeIds + applicableNodeIds,
            autoCompressConfig = newAutoCompressConfig ?: normalized.autoCompressConfig,
        ).normalizeCompressionState().withCompressionUndoSnapshotFrom(normalized)
    }

    internal fun forkPrefix(messageId: Uuid): List<MessageNode> {
        val end = messageNodes.indexOfFirst { node -> node.currentMessage.id == messageId }
        require(end >= 0 && messageNodes[end].id !in compressedMessageNodeIds) { "Unavailable fork point" }
        val point = messageNodes[end]
        val historical = end < messageNodes.lastIndex ||
            (hasUnloadedCompressedNodes && storedNodeOrder.indexOf(point.id) in 0 until storedNodeOrder.lastIndex)
        return messageNodes.take(end + 1).filter { node ->
            node.id !in compressedMessageNodeIds && (!historical || node.messages.all {
                it.mcpTaskRecord()?.finishedBefore(point.currentMessage) != false
            })
        }.also { require(it.lastOrNull()?.id == point.id) { "Unavailable fork point" } }
    }

    // This destructive edit runs only after the persistence layer has restored the full order.
    internal fun truncateAtUser(messageId: Uuid): Conversation {
        check(!hasUnloadedCompressedNodes)
        val end = messageNodes.indexOfFirst { it.currentMessage.id == messageId }
        require(end >= 0 && messageNodes[end].currentMessage.role == MessageRole.USER &&
            messageNodes[end].id !in compressedMessageNodeIds)
        val retained = messageNodes.take(end + 1)
        val ids = retained.mapTo(hashSetOf()) { it.id }
        val covered = compressedMessageNodeIds.intersect(ids)
        if (covered == compressedMessageNodeIds) return copy(messageNodes = retained)
        return copy(
            messageNodes = retained, compressedMessageNodeIds = covered,
            compressedSummary = null, compressedSummaryStateJson = null, compressionUndoSnapshot = null,
        )
    }

    internal fun summaryForRequest(range: ClosedRange<Int>?): String? {
        if (range == null) return compressedSummary
        val target = messageNodes.getOrNull(range.endInclusive + 1) ?: return null
        return compressionStateForFork(target.id).summary
    }

    fun compressionStateForFork(targetNodeId: Uuid): ConversationForkCompressionState {
        if (compressedSummary.isNullOrBlank() || targetNodeId in compressedMessageNodeIds ||
            messageNodes.none { it.id == targetNodeId }
        ) return ConversationForkCompressionState()
        // A summary spanning an interleaved later turn would reveal the future in this fork.
        val order = if (hasUnloadedCompressedNodes) {
            if (storedNodeOrder.isEmpty()) return ConversationForkCompressionState()
            val stored = storedNodeOrder.toHashSet()
            storedNodeOrder + messageNodes.mapNotNull { it.id.takeUnless(stored::contains) }
        } else messageNodes.map { it.id }
        val index = order.indexOf(targetNodeId)
        if (index < 0 || order.drop(index + 1).any { it in compressedMessageNodeIds }) {
            return ConversationForkCompressionState()
        }
        return ConversationForkCompressionState(summary = compressedSummary, summaryStateJson = compressedSummaryStateJson)
    }

    fun getMessageNodeByMessage(message: UIMessage): MessageNode? {
        return messageNodes.firstOrNull { node -> node.messages.contains(message) }
    }

    fun getMessageNodeByMessageId(messageId: Uuid): MessageNode? {
        return messageNodes.firstOrNull { node -> node.messages.any { it.id == messageId } }
    }

    fun deleteMessageFromNode(messageId: Uuid): Conversation? {
        val targetNodeIndex = messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) return null

        val targetNode = messageNodes[targetNodeIndex]
        val targetMessageIndex = targetNode.messages.indexOfFirst { it.id == messageId }
        val remainingMessages = targetNode.messages.filterNot { it.id == messageId }
        val updatedTargetNode = remainingMessages.takeIf { it.isNotEmpty() }?.let { messages ->
            targetNode.copy(
                messages = messages,
                selectIndex = (targetNode.selectIndex - if (targetMessageIndex < targetNode.selectIndex) 1 else 0)
                    .coerceAtMost(messages.lastIndex),
            )
        }
        val updatedNodes = messageNodes.take(targetNodeIndex) + listOfNotNull(updatedTargetNode) +
            messageNodes.drop(targetNodeIndex + 1)
        val removesCompressedContext = targetNode.id in activeCompressedMessageNodeIds

        return copy(
            messageNodes = updatedNodes,
            compressedSummary = if (removesCompressedContext) null else compressedSummary,
            compressedSummaryStateJson = if (removesCompressedContext) null else compressedSummaryStateJson,
            compressedMessageNodeIds = if (updatedTargetNode == null) compressedMessageNodeIds - targetNode.id else compressedMessageNodeIds,
            compressionUndoSnapshot = if (removesCompressedContext) null else compressionUndoSnapshot,
        )
    }

    fun updateCurrentMessages(messages: List<UIMessage>): Conversation {
        val newNodes = this.messageNodes.toMutableList()
        val targetNodeIndices = generationNodeIndices().toList()

        val existingNodeIndexByMessageId = buildMap {
            newNodes.forEachIndexed { nodeIndex, node ->
                node.messages.forEach { message -> put(message.id, nodeIndex) }
            }
        }

        messages.forEachIndexed { index, message ->
            // Whole-conversation transforms may include compressed messages. Match identity first
            // so those messages stay in their original hidden nodes; generation output can still
            // fall back to the visible positional projection used by the streaming pipeline.
            val nodeIndex = existingNodeIndexByMessageId[message.id]
                ?: targetNodeIndices.getOrNull(index)
            val node = if (nodeIndex != null) {
                newNodes[nodeIndex]
            } else {
                message.toMessageNode()
            }

            val newMessages = node.messages.toMutableList()
            var newMessageIndex = node.selectIndex
            if (newMessages.any { it.id == message.id }) {
                newMessages[newMessages.indexOfFirst { it.id == message.id }] = message
            } else {
                newMessages.add(message)
                newMessageIndex = newMessages.lastIndex
            }

            val newNode = node.copy(
                messages = newMessages,
                selectIndex = newMessageIndex
            )

            // 更新newNodes
            if (nodeIndex == null) {
                newNodes.add(newNode)
            } else {
                newNodes[nodeIndex] = newNode
            }
        }

        return this.copy(
            messageNodes = newNodes
        )
    }

    /**
     * Returns the backing node for a message's position in the visible message list.
     * Streaming updates use this to avoid rebuilding every message node for each token.
     */
    fun visibleMessageNodeIndexAt(index: Int): Int? {
        if (index < 0) return null
        return generationNodeIndices().elementAtOrNull(index)
    }

    internal fun summarizedVoiceCallMessageIds(range: ClosedRange<Int>? = null): Set<String> =
        voiceCallSummaryRecordsForGeneration(range).flatMapTo(mutableSetOf()) { it.messageIds }

    // Request history, positional writes and regeneration must count exactly the same nodes.
    internal fun generationNodeIndices(
        range: ClosedRange<Int>? = null,
        pollingReplyIndices: Set<Int> = emptySet(),
    ): Sequence<Int> {
        val archived = activeCompressedMessageNodeIds
        val hidden = summarizedVoiceCallMessageIds(range)
        val indices = range?.let { it.start..it.endInclusive } ?: messageNodes.indices
        return indices.asSequence().filter { index ->
            val node = messageNodes[index]
            node.id !in archived && !node.currentMessage.isStandaloneVoiceCallRecord() &&
                !node.currentMessage.isStandaloneMcpTaskRecord() &&
                (node.currentMessage.mcpTaskReplySource() == null || index in pollingReplyIndices) &&
                (hidden.isEmpty() || node.currentMessage.id.toString() !in hidden)
        }
    }

    /**
     * Updates one node while preserving the other nodes untouched.
     * This is the hot path for streaming assistant responses.
     */
    fun updateMessageAtNodeIndex(nodeIndex: Int?, message: UIMessage): Conversation {
        val newNodes = messageNodes.toMutableList()
        val resolvedNodeIndex = nodeIndex?.takeIf { it in newNodes.indices }
        if (resolvedNodeIndex == null) {
            newNodes += message.toMessageNode()
            return copy(messageNodes = newNodes)
        }

        val node = newNodes[resolvedNodeIndex]
        val newMessages = node.messages.toMutableList()
        val existingMessageIndex = newMessages.indexOfFirst { it.id == message.id }
        val newMessageIndex = if (existingMessageIndex >= 0) {
            newMessages[existingMessageIndex] = message
            node.selectIndex
        } else {
            newMessages += message
            newMessages.lastIndex
        }
        newNodes[resolvedNodeIndex] = node.copy(
            messages = newMessages,
            selectIndex = newMessageIndex,
        )
        return copy(messageNodes = newNodes)
    }

    companion object {
        fun ofId(
            id: Uuid,
            assistantId: Uuid = DEFAULT_ASSISTANT_ID,
            messages: List<MessageNode> = emptyList(),
            newConversation: Boolean = false
        ) = Conversation(
            id = id,
            assistantId = assistantId,
            messageNodes = messages,
            newConversation = newConversation,
        )
    }
}

@Serializable
data class AutoCompressConfig(
    val enabled: Boolean = false,
    val additionalPrompt: String = "",
    val targetTokens: Int = 2000,
    val keepRecentMessages: Int = 32,
    val triggerTokens: Int? = null,
    val contextTokens: Int? = null,
    val repairedChatWindow: Int? = null,
    val repairedChatModelId: Uuid? = null,
    val timeMode: CompressionTimeMode? = null,
    val defaultsRevision: Uuid? = null,
)

data class ConversationForkCompressionState(
    val summary: String? = null,
    val compressedNodeIds: Set<Uuid> = emptySet(),
    val summaryStateJson: String? = null,
)

fun Conversation.messagesForGeneration(messageRange: ClosedRange<Int>? = null): List<UIMessage> {
    return generationNodeIndices(messageRange).map { messageNodes[it].currentMessage }.toList()
}

// With a polling reply removed from the tail, an older assistant message could otherwise be
// continued in place instead of creating a new alternative on the requested node.
internal fun Conversation.regenerationFollowsPollingReply(range: ClosedRange<Int>?, previous: UIMessage?): Boolean {
    if (range == null || previous?.role != MessageRole.ASSISTANT) return false
    for (index in range.endInclusive downTo range.start) {
        val message = messageNodes[index].currentMessage
        if (message.id == previous.id) return false
        if (message.mcpTaskReplySource() != null) return true
    }
    return false
}

internal fun List<MessageNode>.gapsFromStoredIndices(indices: List<Int>): Set<Uuid> = buildSet {
    for (index in 1 until indices.size) {
        if (indices[index] > indices[index - 1] + 1) add(this@gapsFromStoredIndices[index].id)
    }
}

@Serializable
data class MessageNode(
    val id: Uuid = Uuid.random(),
    val messages: List<UIMessage>,
    val selectIndex: Int = 0,
    @Transient
    val isFavorite: Boolean = false,
) {
    val currentMessage get() = if (messages.isEmpty() || selectIndex !in messages.indices) {
        throw IllegalStateException("MessageNode has no valid current message: messages.size=${messages.size}, selectIndex=$selectIndex")
    } else {
        messages[selectIndex]
    }

    val role get() = messages.firstOrNull()?.role ?: MessageRole.USER

    companion object {
        fun of(message: UIMessage) = MessageNode(
            messages = listOf(message),
            selectIndex = 0
        )
    }
}

private fun MessageNode.repairSelectionAndTools(): MessageNode? {
    if (messages.isEmpty()) return null
    val selectedIndex = selectIndex.takeIf { it in messages.indices } ?: 0
    val selected = messages[selectedIndex]
    var hasUnresolvedTool = false
    for (part in selected.parts) {
        if (part is UIMessagePart.Tool && !part.isExecuted) {
            if (part.approvalState.canResumeToolExecution()) {
                return if (selectedIndex == selectIndex) this else copy(selectIndex = selectedIndex)
            }
            hasUnresolvedTool = true
        }
    }
    if (!hasUnresolvedTool) return if (selectedIndex == selectIndex) this else copy(selectIndex = selectedIndex)

    val remaining = messages.filterNot { it.id == selected.id }
    if (remaining.isEmpty()) return null
    val previousIndex = (selectedIndex - 1).takeIf { it in remaining.indices } ?: 0
    return copy(messages = remaining, selectIndex = previousIndex)
}

fun UIMessage.toMessageNode(): MessageNode {
    return MessageNode(
        messages = listOf(this),
        selectIndex = 0
    )
}

fun Assistant.toInitialMessageNodes(): List<MessageNode> = presetMessages.mapIndexed { index, message ->
    if (index == 0 && message.role == MessageRole.ASSISTANT && alternateGreetings.isNotEmpty()) {
        MessageNode(
            messages = listOf(message) + alternateGreetings.map { UIMessage.assistant(it) },
        )
    } else {
        MessageNode.of(message)
    }
}

fun Conversation.momentScopeId(assistant: Assistant): Uuid {
    return personaScopeId(assistant)
}

fun Conversation.personaScopeId(assistant: Assistant): Uuid {
    return if (usesIndependentMomentScope(assistant)) id else assistantId
}

fun Conversation.usesIndependentMomentScope(assistant: Assistant): Boolean {
    val hasConversationSystemPrompt = assistant.allowConversationSystemPrompt &&
        customSystemPrompt?.isNotBlank() == true
    val hasConversationPromptInjection = assistant.allowConversationPromptInjection &&
        (modeInjectionIds.isNotEmpty() || lorebookIds.isNotEmpty())
    return hasConversationSystemPrompt || hasConversationPromptInjection
}

fun Conversation.momentPersonaName(assistant: Assistant): String {
    val fallback = assistant.name.ifBlank { "AI" }
    val prompt = customSystemPrompt
        ?.takeIf { assistant.allowConversationSystemPrompt && it.isNotBlank() }
        ?: return fallback
    return prompt.extractPersonaNameFromPrompt() ?: fallback
}

private fun String.extractPersonaNameFromPrompt(): String? {
    val patterns = listOf(
        Regex("""(?im)(?:人设名字|角色名字|角色名|姓名|名字|名称|昵称)\s*(?:是|为|叫|叫做|名为|[:：])\s*([^\n，。,；;、]{1,40})"""),
        Regex("""(?im)(?:你叫|你名叫|你名为|你叫做)\s*([^\n，。,；;、]{1,40})"""),
    )
    return patterns
        .firstNotNullOfOrNull { pattern ->
            pattern.find(this)?.groupValues?.getOrNull(1)?.cleanPersonaName()
        }
}

private fun String.cleanPersonaName(): String? {
    val stopChars = setOf(
        '，', ',', '。', '.', '；', ';', '：', ':', '\n', '\r', '\t', ' ', '　',
        '/', '|', '）', ')', '】', ']', '》', '>', '、'
    )
    return trim()
        .trim('"', '\'', '“', '”', '「', '」', '『', '』', '《', '》', '<', '>', '【', '】', '[', ']', '(', ')')
        .takeWhile { it !in stopChars }
        .trim()
        .takeIf { it.length in 1..24 }
}

/**
 * 递归展开所有 parts，包括工具调用结果中的嵌套 parts。
 */
private fun List<UIMessagePart>.collectAllParts(): List<UIMessagePart> =
    this + filterIsInstance<UIMessagePart.Tool>().flatMap { it.output.collectAllParts() }

/**
 * 提取 part 中引用的本地文件 URI，新增文件类型时只需在此处添加。
 */
private fun UIMessagePart.fileUri(): Uri? = when (this) {
    is UIMessagePart.Image -> url.takeIf { it.startsWith("file://") }?.toUri()
    is UIMessagePart.Document -> url.takeIf { it.startsWith("file://") }?.toUri()
    is UIMessagePart.Video -> url.takeIf { it.startsWith("file://") }?.toUri()
    is UIMessagePart.Audio -> url.takeIf { it.startsWith("file://") }?.toUri()
    else -> null
}
