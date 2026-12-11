package me.rerere.rikkahub.service

import me.rerere.ai.provider.Model
import me.rerere.ai.registry.ModelRegistry
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.compressionUsageContextVersion
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.data.model.Conversation

internal const val DEFAULT_FALLBACK_MODEL_CONTEXT_TOKENS = 128_000
internal const val DEFAULT_AUTO_COMPRESS_KEEP_RECENT = 32
private const val AUTO_COMPRESS_SAFETY_RATIO = 0.85
private const val MIN_RESERVED_HEADROOM_TOKENS = 16_000
private const val MIN_AUTO_COMPRESS_TRIGGER_TOKENS = 8_000

internal data class CompressionContextBudget(
    val targetKey: String,
    val modelContextTokens: Int,
    val autoCompressTriggerTokens: Int,
    val isAutoResolved: Boolean,
    val hasManualContextLength: Boolean,
    val showUnknownHintBadge: Boolean,
    val showManualContextField: Boolean,
)

internal fun resolveCompressionModel(settings: Settings, chatModel: Model? = settings.getCurrentChatModel()): Model? {
    val base = settings.compressModelId?.let(settings::findModelById) ?: chatModel
    val config = settings.compressOpenAIConfig
    if (!config.enabled || config.modelId.isBlank()) return base
    return (base ?: Model()).copy(
        modelId = config.modelId.trim(),
        contextLength = config.contextLength,
        contextLengthFromApi = config.contextLengthFromApi,
        contextLengthFallbackConfirmed = config.contextLengthFallbackConfirmed,
    )
}

internal fun resolveCompressionContextBudget(settings: Settings, chatModel: Model?): CompressionContextBudget {
    val model = resolveCompressionModel(settings, chatModel)
    val api = settings.compressOpenAIConfig
    val usesIndependentApi = api.enabled && api.modelId.isNotBlank()
    val targetKey = if (usesIndependentApi) {
        "compression-api:${api.baseUrl.trimEnd('/')}:${api.modelId.trim()}"
    } else {
        model?.let { "model:${it.id}" } ?: "chat:unavailable"
    }
    val savedWindow = model?.contextLength?.takeIf { it > 0 }
    val registeredWindow = model?.let { ModelRegistry.resolveContextLength(it.modelId) }
    val hasManual = savedWindow != null && model?.contextLengthFromApi != true
    val autoResolved = (savedWindow != null && model?.contextLengthFromApi == true) || registeredWindow != null
    val window = savedWindow ?: registeredWindow ?: DEFAULT_FALLBACK_MODEL_CONTEXT_TOKENS
    return CompressionContextBudget(
        targetKey = targetKey,
        modelContextTokens = window,
        autoCompressTriggerTokens = modelContextSafetyTriggerTokens(window),
        isAutoResolved = autoResolved,
        hasManualContextLength = hasManual,
        showUnknownHintBadge = !autoResolved && !hasManual && model?.contextLengthFallbackConfirmed != true,
        showManualContextField = !autoResolved,
    )
}

private fun modelContextSafetyTriggerTokens(window: Int): Int {
    val proportionalLimit = (window * AUTO_COMPRESS_SAFETY_RATIO).toInt().coerceAtLeast(1)
    val trigger = minOf(proportionalLimit, window - MIN_RESERVED_HEADROOM_TOKENS)
        .coerceAtLeast(MIN_AUTO_COMPRESS_TRIGGER_TOKENS)
    // A server-reported tiny window must not inherit a minimum trigger larger than its capacity.
    return minOf(trigger, proportionalLimit)
}

internal fun chatModelSafetyTriggerTokens(model: Model?): Int? = model?.let {
    (it.contextLength?.takeIf { length -> length > 0 } ?: ModelRegistry.resolveContextLength(it.modelId))
        ?.let(::modelContextSafetyTriggerTokens)
}

internal fun effectiveAutoCompressionTriggerTokens(
    budget: CompressionContextBudget,
    chatModelSafetyTriggerTokens: Int?,
): Int = minOf(budget.autoCompressTriggerTokens, chatModelSafetyTriggerTokens ?: budget.autoCompressTriggerTokens)

internal data class AutoCompressionPlan(val keepRecentMessages: Int, val compressVisibleNodes: Boolean)

internal fun autoCompressionPlan(
    conversation: Conversation,
    config: AutoCompressConfig?,
    budget: CompressionContextBudget,
    chatModelSafetyTriggerTokens: Int? = null,
): AutoCompressionPlan? {
    val needsRecovery = conversation.compressedSummary.isNullOrBlank() &&
        conversation.activeCompressedMessageNodeIds.isNotEmpty()
    val keep = config?.keepRecentMessages?.takeIf { it > 0 } ?: DEFAULT_AUTO_COMPRESS_KEEP_RECENT
    val threshold = effectiveAutoCompressionTriggerTokens(budget, chatModelSafetyTriggerTokens)
    val triggered = conversation.visibleMessageNodes.size > keep && currentCompressionContextTokens(conversation) >= threshold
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
