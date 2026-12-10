package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.compressionUsageContextVersion
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.data.model.Conversation

internal data class AutoCompressionPlan(val keepRecentMessages: Int, val compressVisibleNodes: Boolean)

internal fun autoCompressionPlan(conversation: Conversation, config: AutoCompressConfig): AutoCompressionPlan? {
    val needsRecovery = conversation.compressedSummary.isNullOrBlank() &&
        conversation.activeCompressedMessageNodeIds.isNotEmpty()
    val keep = config.keepRecentMessages.coerceAtLeast(1)
    val threshold = config.triggerTokens
    val triggered = config.enabled && threshold != null && threshold > 0 && config.keepRecentMessages > 0 &&
        conversation.visibleMessageNodes.size > keep && currentCompressionContextTokens(conversation) >= threshold
    if (!triggered && !needsRecovery) return null
    return AutoCompressionPlan(keep, compressVisibleNodes = triggered)
}

internal fun currentCompressionContextTokens(conversation: Conversation): Long {
    val messages = conversation.visibleMessageNodes.map { it.currentMessage }
    val contextVersion = compressionUsageContextVersion(conversation.compressedSummary, conversation.activeCompressedMessageNodeIds)
    val lastUsageIndex = messages.indexOfLast { message ->
        val usage = message.usage
        message.role == MessageRole.ASSISTANT && usage?.promptTokensReported == true &&
            usage.contextVersion == contextVersion
    }
    if (lastUsageIndex >= 0) {
        val usage = requireNotNull(messages[lastUsageIndex].usage)
        // TokenUsage.merge stores the last request snapshot, not the sum of tool continuations.
        return usage.promptTokens.coerceAtLeast(0).toLong() + usage.completionTokens.coerceAtLeast(0) +
            messages.drop(lastUsageIndex + 1).sumOf { estimateContextMessageTokens(it).toLong() }
    }
    return messages.sumOf { estimateContextMessageTokens(it).toLong() } +
        conversation.compressedSummary?.takeIf { it.isNotBlank() }?.let(::estimateCompressionTokens).orZero()
}

private fun estimateContextMessageTokens(message: UIMessage): Int =
    estimateCompressionTokens("${message.role}: ${message.parts}")

private fun Int?.orZero(): Int = this ?: 0
