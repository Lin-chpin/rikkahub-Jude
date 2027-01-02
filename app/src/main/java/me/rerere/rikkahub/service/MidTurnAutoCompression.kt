package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.MidTurnCompressionRefresh
import me.rerere.rikkahub.data.ai.compressionUsageContextVersion
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.voice.withoutVoiceCallAudioTagsForNormalContext
import me.rerere.rikkahub.data.mcp.mcpTaskSummaryPrompt
import me.rerere.rikkahub.data.voice.voiceCallSummaryPrompt
import kotlin.uuid.Uuid

/** One generation job owns this coordinator; compression never starts a replacement job. */
internal class MidTurnAutoCompression(
    private val settings: Settings,
    private val assistant: Assistant,
    initialMessages: List<UIMessage>,
    private val publish: (List<UIMessage>) -> Unit,
    private val currentConversation: () -> Conversation,
    private val persist: suspend () -> Unit,
    private val compress: suspend (AutoCompressionPlan, AutoCompressConfig?, Int) -> Result<Unit>,
    private val onFailure: (Throwable) -> Unit,
    private val taskCutoff: UIMessage? = null,
    private val context: android.content.Context? = null,
) {
    private val continuationBoundary = initialMessages.size -
        if (initialMessages.lastOrNull()?.getTools()?.any { it.canResumeExecution } == true) 1 else 0
    private val prefixIds = initialMessages.take(continuationBoundary).mapTo(mutableSetOf()) { it.id }
    private val userId = initialMessages.lastOrNull { it.role == MessageRole.USER }?.id
    private var lastCompressedStep = -1
    private var compressionUseless = false
    private var failedReplyId: Uuid? = null

    suspend fun afterToolsStep(
        stepIndex: Int,
        messages: List<UIMessage>,
        executedTools: List<UIMessagePart.Tool>,
    ): MidTurnCompressionRefresh? {
        if (compressionUseless || userId == null) return null
        val activeReplyId = messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.id ?: return null
        if (activeReplyId == failedReplyId) return null
        currentCoroutineContext().ensureActive()
        publish(messages)
        val conversation = currentConversation()
        if (conversation.visibleMessageNodes.any { node ->
                node.currentMessage.getTools().any { it.isPending || it.canResumeExecution }
            }) return null
        val userIndex = conversation.visibleMessageNodes.indexOfFirst { it.currentMessage.id == userId }
        if (userIndex < 0) return null
        // Keep the entire user turn, including earlier assistant tool continuations, not just its last two nodes.
        val protectedCount = conversation.visibleMessageNodes.size - userIndex
        val config = assistant.compressionFor(conversation)
        val chatModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
        val fixedOverheadTokens = estimateStaticContextOverheadTokens(settings, assistant, conversation, context)
        val budget = resolveCompressionContextBudget(settings, chatModel, config)
        val plan = midTurnCompressionPlan(
            conversation, config, budget,
            chatModelSafetyTriggerTokens(chatModel), budget.chatWindow, executedTools,
            fixedOverheadTokens = fixedOverheadTokens,
            context = context,
        ) ?: return null
        if (lastCompressedStep >= 0 && stepIndex - lastCompressedStep <= 1) {
            compressionUseless = true
            return null
        }
        val keep = plan.keepRecentMessages.coerceAtLeast(protectedCount).coerceAtLeast(2)
        if (conversation.compressionCandidates(conversation.visibleMessageNodes, keep, true).isEmpty()) return null
        return try {
            persist()
            compress(plan.copy(keepRecentMessages = keep), config, protectedCount.coerceAtLeast(2)).getOrThrow()
            currentCoroutineContext().ensureActive()
            val updated = currentConversation()
            val version = compressionUsageContextVersion(updated.compressedSummary, updated.compressionContextNodeIds)
            val oldVersion = compressionUsageContextVersion(conversation.compressedSummary, conversation.compressionContextNodeIds)
            if (version == oldVersion) {
                compressionUseless = true
                null
            } else {
                lastCompressedStep = stepIndex
                // Prefix membership is fixed at generation start. Cutting at the latest reply would
                // duplicate earlier tool steps, which already belong to the unchanged continuation tail.
                val prefix = updated.messagesForGeneration(null).filter { it.id in prefixIds }
                    .map(UIMessage::withoutVoiceCallAudioTagsForNormalContext)
                MidTurnCompressionRefresh(
                    prefix, updated.compressedSummary, version,
                    updated.voiceCallSummaryPrompt(), updated.mcpTaskSummaryPrompt(taskCutoff = taskCutoff),
                )
            }
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            failedReplyId = activeReplyId
            onFailure(failure)
            null
        }
    }
}

internal fun shouldAutoCompressBeforeRegeneration(conversation: Conversation, message: UIMessage): Boolean =
    message.role == MessageRole.USER ||
        (message.role == MessageRole.ASSISTANT && conversation.messageNodes.lastOrNull()?.messages?.any { it.id == message.id } == true)
