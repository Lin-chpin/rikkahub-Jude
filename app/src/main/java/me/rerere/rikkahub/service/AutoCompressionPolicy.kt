package me.rerere.rikkahub.service

import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compressionUsageContextVersion
import me.rerere.rikkahub.data.mcp.mcpTaskReplySource
import me.rerere.rikkahub.data.model.Assistant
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
    val usesChatModel: Boolean = true,
    val chatWindow: Int? = null,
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

internal fun resolveCompressionContextBudget(
    settings: Settings, chatModel: Model?, config: AutoCompressConfig? = null,
): CompressionContextBudget {
    val model = resolveCompressionModel(settings, chatModel)
    val api = settings.compressOpenAIConfig
    val usesIndependentApi = api.enabled && api.modelId.isNotBlank()
    val targetKey = if (usesIndependentApi) {
        "compression-api:${api.baseUrl.trimEnd('/')}:${api.modelId.trim()}"
    } else {
        model?.let { "model:${it.id}" } ?: "chat:unavailable"
    }
    val usesChatModel = !usesIndependentApi && model?.id == chatModel?.id
    val repaired = config?.repairedChatWindow?.takeIf { chatModel != null && config.repairedChatModelId == chatModel.id }
    val override = if (usesChatModel && repaired != null) repaired else config?.contextTokens?.takeIf { it > 0 }
    val savedWindow = override ?: model?.contextLength?.takeIf { it > 0 }
    val hasManual = override != null || (savedWindow != null && model?.contextLengthFromApi != true)
    val autoResolved = override == null && savedWindow != null && model?.contextLengthFromApi == true
    val window = savedWindow ?: DEFAULT_FALLBACK_MODEL_CONTEXT_TOKENS
    val canIdentifyModel = !settings.init && model != null
    return CompressionContextBudget(
        targetKey = targetKey,
        usesChatModel = usesChatModel,
        chatWindow = (if (usesChatModel) override else repaired) ?: chatModelContextWindowTokens(chatModel),
        modelContextTokens = window,
        autoCompressTriggerTokens = modelContextSafetyTriggerTokens(window),
        isAutoResolved = autoResolved,
        hasManualContextLength = hasManual,
        showUnknownHintBadge = canIdentifyModel && !autoResolved && !hasManual && model?.contextLengthFallbackConfirmed != true,
        showManualContextField = canIdentifyModel && !autoResolved,
    )
}

// An overflow refers to the chat model, which may have a smaller window than the summarizer.
internal fun AutoCompressConfig.withSavedWindow(
    previous: AutoCompressConfig?, budget: CompressionContextBudget, chatModel: Model?, repairing: Boolean,
): AutoCompressConfig = when {
    repairing && !budget.usesChatModel && chatModel != null -> copy(
        contextTokens = previous?.contextTokens,
        repairedChatWindow = contextTokens,
        repairedChatModelId = chatModel.id,
    )
    budget.usesChatModel -> copy(repairedChatWindow = null, repairedChatModelId = null)
    else -> this
}

private fun modelContextSafetyTriggerTokens(window: Int): Int {
    val proportionalLimit = (window * AUTO_COMPRESS_SAFETY_RATIO).toInt().coerceAtLeast(1)
    val trigger = minOf(proportionalLimit, window - MIN_RESERVED_HEADROOM_TOKENS)
        .coerceAtLeast(MIN_AUTO_COMPRESS_TRIGGER_TOKENS)
    // A server-reported tiny window must not inherit a minimum trigger larger than its capacity.
    return minOf(trigger, proportionalLimit)
}

internal fun chatModelSafetyTriggerTokens(model: Model?): Int? =
    model?.contextLength?.takeIf { it > 0 }?.let(::modelContextSafetyTriggerTokens)

internal fun chatModelContextWindowTokens(model: Model?): Int? =
    model?.contextLength?.takeIf { it > 0 }

internal fun effectiveAutoCompressionTriggerTokens(
    budget: CompressionContextBudget,
    chatModelSafetyTriggerTokens: Int?,
    config: AutoCompressConfig? = null,
): Int {
    // The compression model can split its input. Its capacity must not override a user's trigger.
    return config?.triggerTokens?.takeIf { it > 0 }
        ?: chatModelSafetyTriggerTokens?.takeIf { it > 0 }
        ?: budget.autoCompressTriggerTokens
}

internal fun compressionTriggerExceedsChatWindow(
    triggerTokens: Int?,
    chatModelWindowTokens: Int?,
): Boolean {
    val trigger = triggerTokens?.takeIf { it > 0 } ?: return false
    val window = chatModelWindowTokens?.takeIf { it > 0 } ?: return false
    return trigger >= window
}

internal data class AutoCompressionPlan(val keepRecentMessages: Int, val compressVisibleNodes: Boolean)

internal fun autoCompressionPlan(
    conversation: Conversation,
    config: AutoCompressConfig?,
    budget: CompressionContextBudget,
    chatModelSafetyTriggerTokens: Int? = null,
    fixedOverheadTokens: Long = 0L,
): AutoCompressionPlan? {
    val keep = config?.keepRecentMessages?.takeIf { it > 0 } ?: DEFAULT_AUTO_COMPRESS_KEEP_RECENT
    val threshold = effectiveAutoCompressionTriggerTokens(budget, chatModelSafetyTriggerTokens, config)
    val triggered = conversation.visibleMessageNodes.count { it.currentMessage.mcpTaskReplySource() == null } > keep &&
        currentCompressionContextTokens(conversation, fixedOverheadTokens) >= threshold
    if (!triggered) return null
    return AutoCompressionPlan(keep, compressVisibleNodes = triggered)
}

internal fun estimateStaticContextOverheadTokens(
    settings: Settings,
    assistant: Assistant,
    conversation: Conversation,
): Long {
    var total = 0L
    val systemPrompt = if (assistant.allowConversationSystemPrompt && !conversation.customSystemPrompt.isNullOrBlank()) {
        conversation.customSystemPrompt
    } else {
        assistant.systemPrompt
    }
    if (systemPrompt.isNotBlank()) total += estimateCompressionTokens(systemPrompt)
    total += assistant.presetMessages.sumOf { estimateContextMessageTokens(it).toLong() }

    val activeModeIds = if (assistant.allowConversationPromptInjection && conversation.modeInjectionIds.isNotEmpty()) {
        conversation.modeInjectionIds
    } else {
        assistant.modeInjectionIds
    }
    settings.modeInjections
        .filter { it.enabled && it.id in activeModeIds && it.content.isNotBlank() }
        .forEach { total += estimateCompressionTokens(it.content) }

    val activeLorebookIds = if (assistant.allowConversationPromptInjection && conversation.lorebookIds.isNotEmpty()) {
        conversation.lorebookIds
    } else {
        assistant.lorebookIds
    }
    settings.lorebooks
        .filter { it.enabled && it.id in activeLorebookIds }
        .forEach { book ->
            book.entries
                .filter { it.enabled && it.constantActive && it.content.isNotBlank() }
                .forEach { total += estimateCompressionTokens(it.content) }
        }

    // Tool definitions and built-in feature prompts sent alongside every request.
    total += assistant.localTools.size * 250L
    if (assistant.webSearchEnabled) total += 400L
    if (assistant.momentsEnabled) total += 450L
    if (assistant.anonymousQuestionBoxEnabled) total += 350L
    if (assistant.enabledSkills.isNotEmpty()) total += 250L + assistant.enabledSkills.size * 120L

    settings.mcpServers
        .filter { it.id in assistant.mcpServers && it.commonOptions.enable }
        .forEach { server ->
            if (server.commonOptions.usageGuide.isNotBlank()) {
                total += estimateCompressionTokens(server.commonOptions.usageGuide)
            }
            server.commonOptions.tools
                .filter { it.enable }
                .forEach { tool ->
                    val toolText = buildString {
                        append(tool.name)
                        tool.description?.let { append(' ').append(it) }
                        tool.inputSchema?.let { append(' ').append(it.toString()) }
                    }
                    total += estimateCompressionTokens(toolText)
                }
        }
    return total
}

internal fun currentCompressionContextTokens(
    conversation: Conversation,
    fixedOverheadTokens: Long = 0L,
): Long {
    val messages = conversation.visibleMessageNodes.mapNotNull {
        it.currentMessage.takeIf { message -> message.mcpTaskReplySource() == null }
    }
    val contextVersion = compressionUsageContextVersion(conversation.compressedSummary, conversation.compressionContextNodeIds)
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
    return fixedOverheadTokens.coerceAtLeast(0L) +
        messages.sumOf { estimateContextMessageTokens(it).toLong() } +
        conversation.compressedSummary?.takeIf { it.isNotBlank() }?.let(::estimateCompressionTokens).orZero()
}

internal fun estimateToolOutputsTokens(executedTools: List<UIMessagePart.Tool>): Long =
    executedTools.sumOf { tool ->
        val nameTokens = if (tool.toolName.isBlank()) 0 else estimateCompressionTokens(tool.toolName)
        nameTokens.toLong() + tool.output.sumOf(::estimateContextPartTokens)
    }

internal fun midTurnCompressionPlan(
    conversation: Conversation,
    config: AutoCompressConfig?,
    budget: CompressionContextBudget,
    chatModelSafetyTriggerTokens: Int? = null,
    chatModelWindowTokens: Int? = null,
    executedToolsInStep: List<UIMessagePart.Tool>,
    fixedOverheadTokens: Long = 0L,
): AutoCompressionPlan? {
    val visible = conversation.visibleMessageNodes.filter { it.currentMessage.mcpTaskReplySource() == null }
    val visibleCount = visible.size
    if (visibleCount <= 2) return null
    val keep = (config?.keepRecentMessages?.takeIf { it > 0 } ?: DEFAULT_AUTO_COMPRESS_KEEP_RECENT).coerceAtLeast(2)
    val contextVersion = compressionUsageContextVersion(conversation.compressedSummary, conversation.compressionContextNodeIds)
    val latest = visible.lastOrNull()?.currentMessage
    val latestUsage = latest?.usage
    // A matching usage snapshot precedes this step's in-place tool outputs. Fallback estimation
    // already reads the completed parts, so adding them a second time would overestimate.
    val hasCurrentUsage = latest?.role == MessageRole.ASSISTANT &&
        latestUsage?.promptTokensReported == true && latestUsage.contextVersion == contextVersion
    val estimated = currentCompressionContextTokens(conversation, fixedOverheadTokens) +
        if (hasCurrentUsage) estimateToolOutputsTokens(executedToolsInStep) else 0L
    if (estimated < effectiveAutoCompressionTriggerTokens(budget, chatModelSafetyTriggerTokens, config)) return null
    if (visibleCount > keep) return AutoCompressionPlan(keep, compressVisibleNodes = true)
    val physicalWindow = minOf(budget.modelContextTokens, chatModelWindowTokens ?: budget.modelContextTokens)
    if (estimated < (physicalWindow * 0.95).toLong()) return null
    return AutoCompressionPlan((visibleCount / 2).coerceIn(2, visibleCount - 1), compressVisibleNodes = true)
}

private fun estimateContextMessageTokens(message: UIMessage): Int =
    message.parts.sumOf(::estimateContextPartTokens)

private fun estimateContextPartTokens(part: UIMessagePart): Int = when (part) {
    is UIMessagePart.Text -> if (part.text.isEmpty()) 0 else estimateCompressionTokens(part.text)
    is UIMessagePart.Tool -> {
        val nameTokens = if (part.toolName.isEmpty()) 0 else estimateCompressionTokens(part.toolName)
        val inputTokens = if (part.input.isEmpty()) 0 else estimateCompressionTokens(part.input)
        nameTokens + inputTokens + part.output.sumOf(::estimateContextPartTokens)
    }
    is UIMessagePart.ToolCall -> {
        val nameTokens = if (part.toolName.isEmpty()) 0 else estimateCompressionTokens(part.toolName)
        val argTokens = if (part.arguments.isEmpty()) 0 else estimateCompressionTokens(part.arguments)
        nameTokens + argTokens
    }
    is UIMessagePart.ToolResult -> {
        val nameTokens = if (part.toolName.isEmpty()) 0 else estimateCompressionTokens(part.toolName)
        nameTokens + estimateCompressionTokens(part.content.toString())
    }
    is UIMessagePart.Document -> if (part.fileName.isEmpty()) 0 else estimateCompressionTokens(part.fileName)
    is UIMessagePart.Audio -> estimateAudioPartTokens(part)
    // Historical reasoning chains, internal metadata/signatures, and binary media URIs are not sent as plain text.
    is UIMessagePart.Reasoning,
    is UIMessagePart.Image,
    is UIMessagePart.Video,
    UIMessagePart.Search,
    -> 0
}

private fun estimateAudioPartTokens(part: UIMessagePart.Audio): Int {
    val cached = me.rerere.rikkahub.data.voice.AudioTranscriptCache.getTranscriptSync(null, part.url)
    if (!cached.isNullOrBlank()) return estimateCompressionTokens(cached)
    val file = runCatching {
        if (part.url.startsWith("file://")) java.io.File(java.net.URI(part.url)) else null
    }.getOrNull()?.takeIf { it.isFile && it.length() > 0L }
    if (file != null) {
        val approxSeconds = if (file.extension.lowercase() == "wav") {
            (file.length() / 32_000.0).coerceAtLeast(1.0)
        } else {
            // ~28 kbps AAC ≈ 3.5 KB/s
            (file.length() / 3_500.0).coerceAtLeast(1.0)
        }
        return (approxSeconds * 32.0).toInt().coerceAtLeast(64)
    }
    return 64
}

private fun Int?.orZero(): Int = this ?: 0
