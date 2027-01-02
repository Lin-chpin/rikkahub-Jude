package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.core.merge
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderRequestDiagnosticContext
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.GoogleAuthType
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.usesGptChatPrefix
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.SYSTEM_PROMPT_DYNAMIC_SECTION
import me.rerere.ai.ui.SYSTEM_PROMPT_SECTION_METADATA_KEY
import me.rerere.ai.ui.SYSTEM_PROMPT_STABLE_SECTION
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.handleMessageChunk
import me.rerere.ai.util.GenerationRequestCorrelation
import me.rerere.ai.util.GenerationResponseDiagnostics
import me.rerere.ai.util.GenerationTimingTrace
import me.rerere.ai.util.HttpException
import me.rerere.common.http.AudioInputError
import me.rerere.common.http.PrivateHttpFailure
import me.rerere.ai.util.textCharacterCount
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.MessageQuoteStream
import me.rerere.rikkahub.data.ai.transformers.MessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.STICKER_PROTOCOL
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.ChatImageRecall
import me.rerere.rikkahub.data.ai.tools.runtime.*
import me.rerere.rikkahub.data.ai.tools.ToolCatalog
import me.rerere.rikkahub.data.ai.gemini.HistoricalImageOcr
import me.rerere.rikkahub.data.ai.gemini.historicalImageSupplementUrl
import me.rerere.rikkahub.data.ai.gemini.withGeminiSubscriptionCompressedSummary
import me.rerere.rikkahub.data.ai.gemini.projectHistoricalImages
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.canSuggestStickers
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.ai.tools.EmergentRecall
import me.rerere.rikkahub.data.ai.transformers.resolveEffectiveLorebookIds
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.voice.AudioTranscriptCache
import me.rerere.rikkahub.data.voice.findVoiceTranscriptRemovalRanges
import me.rerere.rikkahub.data.voice.formatVoiceTranscriptForDisplay
import me.rerere.rikkahub.data.voice.withoutLeakedVoicePace
import me.rerere.rikkahub.data.voice.supportsImageInput
import me.rerere.common.android.recordToolImages
import me.rerere.ai.provider.supportsAudioInput
import okhttp3.OkHttpClient
import org.koin.core.context.GlobalContext
import me.rerere.rikkahub.data.voice.CHAT_VOICE_REPLY_TOOL_NAME
import me.rerere.rikkahub.data.voice.chatVoiceReplyError
import me.rerere.rikkahub.utils.applyPlaceholders
import java.io.File
import java.net.URI
import java.util.Locale
import kotlin.time.Clock
import kotlin.uuid.Uuid
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val TAG = "GenerationHandler"
// The implementation lives in the public source set, so the shared generation layer matches its wire name.
private const val SENTINEL_OBSERVE_TOOL_NAME = "sentinel_observe"

internal fun List<UIMessage>.withoutUnavailableHeartbeatSentinelHistory(
    availableToolNames: Set<String>,
    requestSource: String,
    preserveTailFromIndex: Int = size,
): List<UIMessage> {
    if (!requestSource.equals("Normal", ignoreCase = true) || SENTINEL_OBSERVE_TOOL_NAME in availableToolNames) {
        return this
    }

    // Keep this request's continuation tail so the model can see corrective tool results from the current turn.
    val splitIndex = preserveTailFromIndex.coerceIn(0, size)
    val historicalMessages = take(splitIndex).mapNotNull { message ->
        var removedSentinelProtocol = false
        val parts = message.parts.mapNotNull { part ->
            when (part) {
                is UIMessagePart.Tool -> {
                    if (part.toolName == SENTINEL_OBSERVE_TOOL_NAME) {
                        removedSentinelProtocol = true
                        null
                    } else {
                        val output = part.output.filterNot { it.isHeartbeatSentinelProtocol() }
                        if (output.size != part.output.size) {
                            removedSentinelProtocol = true
                            part.copy(output = output)
                        } else {
                            part
                        }
                    }
                }
                else -> if (part.isHeartbeatSentinelProtocol()) {
                    removedSentinelProtocol = true
                    null
                } else {
                    part
                }
            }
        }
        when {
            !removedSentinelProtocol -> message
            parts.isEmpty() -> null
            else -> message.copy(parts = parts)
        }
    }
    return historicalMessages + drop(splitIndex)
}

private fun UIMessagePart.isHeartbeatSentinelProtocol(): Boolean = when (this) {
    is UIMessagePart.ToolCall -> toolName == SENTINEL_OBSERVE_TOOL_NAME
    is UIMessagePart.ToolResult -> toolName == SENTINEL_OBSERVE_TOOL_NAME
    else -> false
}

internal fun unavailableHeartbeatSentinelMessage(requestSource: String, toolName: String): String? =
    if (requestSource.equals("Normal", ignoreCase = true) && toolName == SENTINEL_OBSERVE_TOOL_NAME) {
        "当前是用户主动发起的正常聊天，不是后台心跳。sentinel_observe 在此模式不可用；请直接自然回复用户，不要模仿心跳汇报或再次尝试调用该工具。"
    } else {
        null
    }

internal fun generationStepContextMessages(
    stablePrefix: List<UIMessage>,
    continuationBoundary: Int,
    messages: List<UIMessage>,
): List<UIMessage> = buildList {
    // Remove local evidence before historical thumbnails and OCR, without changing write-back indices.
    stablePrefix.forEach { add(it.withoutSentinelCaptures()) }
    for (index in continuationBoundary until messages.size) add(messages[index].withoutSentinelCaptures())
}

@Serializable
sealed interface GenerationChunk {
    data class Messages(
        val messages: List<UIMessage>
    ) : GenerationChunk
}

internal data class GenerationStepLimit(
    val maxToolSteps: Int,
    val finalResponseAfterLimit: Boolean,
) {
    val requestCount: Int
        get() = maxToolSteps + if (finalResponseAfterLimit) 1 else 0

    fun allowsTools(stepIndex: Int): Boolean = stepIndex < maxToolSteps

    fun allowsDynamicToolPrompt(stepIndex: Int): Boolean = allowsTools(stepIndex)
}

// The receipt applies to this whole request, including any final answer after the last tool step.
internal inline fun executeGenerationTools(
    tools: List<UIMessagePart.Tool>,
    scope: ExecutionScope,
    pollingTurnEnded: () -> Boolean,
    execute: (UIMessagePart.Tool) -> Unit,
): Boolean {
    for (tool in tools) {
        execute(tool)
        if (scope == ExecutionScope.MCP_POLLING && pollingTurnEnded()) return true
    }
    return false
}

class GenerationHandler(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val json: Json,
    private val memoryRepo: MemoryRepository,
    private val conversationRepo: ConversationRepository,
    private val aiLoggingManager: AILoggingManager,
    private val toolCatalog: ToolCatalog,
) {
    private val diagnosticConversationTags = DiagnosticConversationTags(context)
    private val requestContextDiagnostics = RequestContextDiagnostics()
    private val nextTurn = NextTurnPreparation()
    private val recall by lazy { EmergentRecall(context, providerManager) }

    internal val maintenance = GenerationMaintenanceGate()

    fun generateText(
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer> = emptyList(),
        outputTransformers: List<OutputMessageTransformer> = emptyList(),
        assistant: Assistant,
        memories: List<AssistantMemory>? = null,
        includeMemoriesInPrompt: Boolean = assistant.enableMemory,
        tools: List<Tool> = emptyList(),
        maxSteps: Int = 256,
        finalResponseAfterMaxSteps: Boolean = false,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationContextSummary: String? = null,
        conversationUsageContextVersion: String? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        extraSystemPrompt: String? = null,
        runtimeStateSystemPrompt: String? = null,
        runtimeUserContextPrompt: String? = null,
        requestMessageParts: List<UIMessagePart> = emptyList(),
        requestMessagePartsEnabled: suspend () -> Boolean = { true },
        runtimeOptions: ToolRuntimeOptions = ToolRuntimeOptions(),
        maxTokensOverride: Int? = null,
        providerOverride: ProviderSetting? = null,
        conversationId: Uuid? = null,
        sessionIdOverride: String? = null,
        requestSource: String = "Other",
        startNewAssistantMessage: Boolean = false,
        suppressContentLogs: Boolean = false,
        onInputWarning: (Throwable) -> Unit = {},
        voiceCallTiming: GenerationTimingTrace? = null,
        diagnosticTurn: Int? = null,
        onVoiceToolStep: ((GenerationResponseDiagnostics, ((String) -> Unit)?) -> Unit)? = null,
        quoteConversation: Conversation? = null,
        onPendingQuote: (List<UIMessage>?) -> Unit = {},
        voiceCallSummaryPrompt: String? = null,
        mcpTaskSummaryPrompt: String? = null,
        onStepUsage: ((TokenUsage) -> Unit)? = null,
        onAfterToolsStep: (suspend (Int, List<UIMessage>, List<UIMessagePart.Tool>) -> MidTurnCompressionRefresh?)? = null,
        onBeforeToolsStep: ((List<UIMessage>) -> Unit)? = null,
        runtimeProtocolPrompt: String? = null,
        imageRecall: ChatImageRecall? = null,
        pollingTurnEnded: () -> Boolean = { false },
    ): Flow<GenerationChunk> = maintenance.track(flow<GenerationChunk> {
        val generationStartedAt = System.nanoTime()
        val generationElapsedStart = android.os.SystemClock.elapsedRealtime()
        val provider = providerOverride ?: model.findProvider(settings.providers)
            ?: error("Provider not found")
        val providerImpl = providerManager.getProviderByType(provider)
        val useGptChatPrefix = requestSource == "Normal" && provider is ProviderSetting.OpenAI &&
            usesGptChatPrefix(model.modelId, assistant.customBodies + model.customBodies, provider.useResponseApi)
        val projectGeminiRelayToolHistory = shouldProjectGeminiRelayToolHistory(model, provider)
        val stepLimit = GenerationStepLimit(maxSteps, finalResponseAfterMaxSteps)
        val initialMessages = messages
        val preparation = nextTurn.takeIf { requestSource == "Normal" && conversationId != null }
        val resumesPendingTools = initialMessages.lastOrNull()?.getTools()?.any { it.canResumeExecution } == true
        val continuationBoundary = initialMessages.size - if (resumesPendingTools) 1 else 0
        val initialPrefix = initialMessages.take(continuationBoundary)
        var stablePrefix = initialPrefix
        var activeCallSummary = voiceCallSummaryPrompt
        var activeTaskSummary = mcpTaskSummaryPrompt
        var activeContextSummary = conversationContextSummary
        var activeUsageContextVersion = conversationUsageContextVersion
        val initialContextMessages = generationStepContextMessages(stablePrefix, continuationBoundary, initialMessages)
        val protectReferencedImages = requestSource != "Heartbeat" && imageRecall?.hasSelection != true
        val compactVisionHistory = requestSource == "Normal" && model.supportsImageInput()
        val preserveImageGenerationCalls = provider is ProviderSetting.OpenAI &&
            provider.useResponseApi && model.supportsImageInput()
        val historicalImageSupplementUrl = initialContextMessages.historicalImageSupplementUrl(protectReferencedImages)
        val historicalImageOcr = conversationId?.let {
            HistoricalImageOcr.prepare(
                context, it, initialContextMessages, protectReferencedImages,
                compactVisionHistory = compactVisionHistory,
                preserveImageGenerationCalls = preserveImageGenerationCalls,
            )
        }
        val pendingHistoricalImages = historicalImageOcr?.pending?.toMutableList() ?: mutableListOf()
        if (pendingHistoricalImages.isNotEmpty()) HistoricalImageOcr.warm(context, pendingHistoricalImages)
        val imageLocks = historicalImageOcr?.lockedOutcomes.orEmpty().toMutableMap()
        val imageThumbnails = historicalImageOcr?.lockedThumbnails.orEmpty().toMutableMap()
        val imagePreviews = historicalImageOcr?.previews.orEmpty().toMutableMap()

        var messages: List<UIMessage> = initialMessages
        var startNewAssistantMessagePending = startNewAssistantMessage
        val repetitionGuard = if (assistant.streamOutput) StreamRepetitionGuard() else null
        val activeMemories = if (assistant.enableMemory && includeMemoriesInPrompt) {
            memories ?: memoryRepo.getMemories(me.rerere.rikkahub.data.model.MemoryScope.assistant(assistant.id))
        } else emptyList()
        // 工具续轮复用同一组 ID，避免重复请求并保持历史注入位置稳定。
        val recalled = if (requestSource == "Normal" && assistant.enableEmergentMemory) {
            recall.select(settings, model, assistant, initialMessages, conversationId, conversationLorebookIds,
                assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank())
        } else emptySet()
        val session = ChatToolFactory.runtime(
            settings, assistant, tools, runtimeOptions, toolCatalog, model.tools.size,
        )

        val conversationTag = conversationId?.let { runCatching { diagnosticConversationTags.tag(it) }.getOrNull() }
        val turn = diagnosticTurn ?: messages.count { it.role == MessageRole.USER }
        val audioFallback = AudioInputFallback(requestSource, onInputWarning) {
            var disabled = false
            GlobalContext.get().get<SettingsStore>().update { latest ->
                val providers = latest.providers.disableRejectedAudio(model, provider) ?: return@update latest
                disabled = true
                latest.copy(providers = providers)
            }
            disabled
        }
        for (stepIndex in 0 until stepLimit.requestCount) {
            val correlation = GenerationRequestCorrelation(conversationTag, turn, stepIndex)
            val diagnostics = if (requestSource == "Normal") {
                GenerationResponseDiagnostics(correlation, model.id.toString())
            } else null
            val toolLog = ToolDiagnostics(session.mode, requestSource, model.id.toString(), correlation, diagnostics)
            val timing = GenerationTimingTrace(
                // Include initial history, memory and tool preparation in the first step.
                startedAt = if (stepIndex == 0) generationStartedAt else System.nanoTime(),
                elapsedStart = if (stepIndex == 0) generationElapsedStart else android.os.SystemClock.elapsedRealtime(),
                recordSummary = { fields ->
                    val last = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
                    toolLog.summary(fields, last?.getTools().orEmpty().filterNot { it.isExecuted })
                },
                scope = "generation:$conversationId:$stepIndex",
                request = correlation,
                response = diagnostics,
            )
            timing.mark("step_started")
            Log.i(TAG, "streamText: start step #$stepIndex (${model.id})")

            val contextMessages = if (stepIndex == 0) initialContextMessages
                else generationStepContextMessages(stablePrefix, continuationBoundary, messages)
            val projectedHistory = if (historicalImageOcr != null && conversationId != null) {
                val continued = if (stepIndex > 0) {
                    val tail = contextMessages.drop(stablePrefix.size)
                    if (tail.isEmpty()) null else HistoricalImageOcr.prepare(
                        context, conversationId, tail, protectReferencedImages,
                        compactVisionHistory = compactVisionHistory,
                        preserveImageGenerationCalls = preserveImageGenerationCalls,
                    )
                } else null
                if (continued != null) {
                    imageLocks.putAll(continued.lockedOutcomes)
                    imageThumbnails.putAll(continued.lockedThumbnails)
                    imagePreviews.putAll(continued.previews)
                    pendingHistoricalImages.addAll(continued.pending)
                    if (continued.pending.isNotEmpty()) HistoricalImageOcr.warm(context, continued.pending)
                }
                fun project() = contextMessages.projectHistoricalImages(
                    previews = imagePreviews,
                    protectReferencedImages = protectReferencedImages,
                    supplementImageUrl = historicalImageSupplementUrl,
                    lockedOutcomes = imageLocks,
                    lockedThumbnails = imageThumbnails,
                    preserveImageGenerationCalls = preserveImageGenerationCalls,
                    compactVisionHistory = compactVisionHistory,
                )
                var projection = project()
                if (projection.newlyLocked.isNotEmpty()) {
                    val winners = HistoricalImageOcr.lockProjections(
                        context, conversationId, projection.newlyLocked,
                        compactVisionHistory = compactVisionHistory,
                    )
                    imageLocks.putAll(projection.newlyLocked)
                    if (winners != null) {
                        imageLocks.putAll(winners.lockedOutcomes)
                        imageThumbnails.putAll(winners.lockedThumbnails)
                        projection = project()
                    }
                }
                if (projection.newlyLocked.isNotEmpty() || projection.lockedProjectionHits > 0) {
                    val timedOut = if (stepIndex == 0) historicalImageOcr.warmWaitTimedOut else continued?.warmWaitTimedOut == true
                    DiagnosticLogStore.record(DiagnosticEventKind.GENERATION_STAGE, mapOf(
                        DiagnosticField.LOCKED_PROJECTION_HITS to DiagnosticValue.NumberValue(projection.lockedProjectionHits.toLong()),
                        DiagnosticField.NEWLY_LOCKED_PROJECTIONS to DiagnosticValue.NumberValue(projection.newlyLocked.size.toLong()),
                        DiagnosticField.BUDGET_OMITTED_COUNT to DiagnosticValue.NumberValue(projection.budgetOmittedCount.toLong()),
                        DiagnosticField.WARM_WAIT_TIMED_OUT to DiagnosticValue.BooleanValue(timedOut),
                    ))
                    Log.i(
                        "HistoricalImageOcr",
                        "replaced_images=${projection.replacedImages} thumbnail_bytes=${projection.thumbnailBytes} " +
                            "omitted_images=${projection.omittedImages}",
                    )
                }
                projection
            } else null
            session.prepare(stepLimit.allowsTools(stepIndex))
            val toolsInternal = session.exposedTools()
            // Sentinel filtering can shorten the prefix, but preserves this turn's tool results.
            val atDepthContinuationTailCount = contextMessages.drop(stablePrefix.size)
                .count { it.role != MessageRole.SYSTEM }
            val projected = projectedHistory?.messages ?: contextMessages
            val cleaned = if (preparation != null && conversationId != null) preparation.history(conversationId, projected)
                else projected.map { it.forRequestHistory() }
            val requestContextMessages = cleaned.withoutUnavailableHeartbeatSentinelHistory(
                availableToolNames = toolsInternal.mapTo(mutableSetOf()) { it.name },
                requestSource = requestSource,
                preserveTailFromIndex = stablePrefix.size,
            )

            // Filtering can expose an older user message at the tail. Only the original input is eligible.
            val currentAudio = currentAudioMessage(initialMessages, requestSource)
            // Check if we have tool calls ready to continue after user interaction.
            val pendingTools = messages.lastOrNull()?.getTools()?.filter {
                it.canResumeExecution
            } ?: emptyList()

            val toolsToProcess: List<UIMessagePart.Tool>
            var transcript: InlineAudioTranscript? = null

            // Skip generation if we have approved/denied tool calls to handle
            if (pendingTools.isEmpty()) {
                val quoteStream = quoteConversation?.takeIf { assistant.enableAiMessageQuote }?.let {
                    MessageQuoteStream(it, requestContextMessages, onPendingQuote).apply {
                        resolveImage = imageRecall?.let { recall -> recall::resolveCitation }
                    }
                }
                suspend fun invokeGenerateInternal(forceAudioAsText: Boolean): Boolean {
                    transcript = null
                    return generateInternal(
                        assistant = assistant,
                        settings = settings,
                        messages = messages,
                        contextMessages = requestContextMessages,
                        imageRecall = imageRecall,
                        atDepthContinuationTailCount = atDepthContinuationTailCount,
                        onUpdateMessages = { rawUpdated ->
                            audioFallback.responseStarted()
                            val stripped = stripAudioTranscript(rawUpdated, transcript)
                            val last = stripped.lastOrNull()
                            val clean = when (requestSource) {
                                "VoiceCall" -> last
                                "Normal" -> last?.extractInlineTranslation()?.withoutLeakedVoicePace()
                                else -> last?.withoutLeakedVoicePace()
                            }
                            val it = if (clean == null || clean === last) stripped else stripped.dropLast(1) + clean
                            timing.markOnce("output_transforms_started")
                            timing.firstText("text_before_transforms", it.lastOrNull())
                            messages = it.transforms(
                                transformers = outputTransformers,
                                context = context,
                                model = model,
                                assistant = assistant,
                                settings = settings
                            )
                            timing.firstText("text_after_transforms", messages.lastOrNull())
                            timing.markOnce("output_transforms_finished")
                            val visualMessages = messages.visualTransforms(
                                quoteStream = quoteStream,
                                transformers = outputTransformers,
                                context = context,
                                model = model,
                                assistant = assistant,
                                settings = settings,
                            )
                            timing.firstText("text_after_visual_transforms", visualMessages.lastOrNull())
                            timing.markOnce("visual_transforms_finished")
                            emit(GenerationChunk.Messages(visualMessages))
                            timing.firstText("text_event_emitted", visualMessages.lastOrNull())
                        },
                        transformers = inputTransformers,
                        model = model,
                        providerImpl = providerImpl,
                        provider = provider,
                        tools = toolsInternal,
                        // Provider-hosted actions do not go through ToolRuntime's polling guard.
                        builtInToolsEnabled = runtimeOptions.scope != ExecutionScope.MCP_POLLING &&
                            stepLimit.allowsTools(stepIndex),
                        memories = activeMemories,
                        includeMemoriesInPrompt = assistant.enableMemory && includeMemoriesInPrompt,
                        recalledEntryIds = recalled,
                        stream = assistant.streamOutput,
                        processingStatus = processingStatus,
                        onInputWarning = onInputWarning,
                        conversationSystemPrompt = conversationSystemPrompt,
                        conversationContextSummary = activeContextSummary,
                        conversationUsageContextVersion = activeUsageContextVersion,
                        conversationModeInjectionIds = conversationModeInjectionIds,
                        conversationLorebookIds = conversationLorebookIds,
                        extraSystemPrompt = extraSystemPrompt,
                        toolSession = session,
                        stableToolMenu = session.stableMenu(preparation),
                        dynamicToolPrompt = if (stepLimit.allowsDynamicToolPrompt(stepIndex)) {
                            session.dynamicPrompt(preparation)
                        } else {
                            null
                        },
                        useGptChatPrefix = useGptChatPrefix,
                        runtimeStateSystemPrompt = listOfNotNull(
                            activeCallSummary, runtimeStateSystemPrompt, runtimeProtocolPrompt.takeIf { useGptChatPrefix },
                        )
                            .joinToString("\n\n").takeIf { it.isNotBlank() },
                        // Timeline, anonymous questions and tool summaries must retain user authority.
                        runtimeUserContextPrompt = listOfNotNull(
                            runtimeProtocolPrompt.takeUnless { useGptChatPrefix }, runtimeUserContextPrompt, activeTaskSummary,
                        )
                            .joinToString("\n\n").ifBlank { null },
                        requestMessageParts = requestMessageParts.onlyWhile(requestMessagePartsEnabled),
                        maxTokensOverride = maxTokensOverride,
                        conversationId = conversationId,
                        sessionIdOverride = sessionIdOverride,
                        onStepUsage = onStepUsage,
                        diagnosticTrace = if (provider is ProviderSetting.OpenAI && conversationId != null) {
                            requestContextDiagnostics.begin(
                                conversationId.toString(), requestSource,
                                if (provider.useResponseApi) "Responses" else "ChatCompletions",
                                "${provider.id}:${provider.baseUrl}:${provider.chatCompletionsPath}:${provider.responsesPath}:${provider.authType}",
                            )
                        } else null,
                        startNewAssistantMessage = startNewAssistantMessagePending,
                        projectGeminiRelayToolHistory = projectGeminiRelayToolHistory,
                        suppressContentLogs = suppressContentLogs || imageRecall?.active == true,
                        requestSource = requestSource,
                        timing = timing,
                        voiceCallTiming = voiceCallTiming,
                        repetitionGuard = repetitionGuard,
                        forceAudioAsText = forceAudioAsText,
                        currentAudioId = currentAudio?.id,
                        backfillHistory = stepIndex == 0 && usesInlineTranscript(requestSource),
                        onDirectAudioRequest = { latestUserAudioUrl ->
                            audioFallback.beginDirectRequest()
                            transcript = InlineAudioTranscript(requestSource) { text ->
                                AudioTranscriptCache.putDirect(context, latestUserAudioUrl, text, "inline_model")
                            }
                        },
                    ).also { stopped ->
                        diagnostics?.inlineTranslationAttached = messages.lastOrNull()?.annotations
                            ?.any { it is UIMessageAnnotation.InlineTranslation } == true
                        timing.finish(
                            requestSource,
                            model.id.toString(),
                            when {
                                stopped -> "aborted_repetition"
                                diagnostics?.failureStage == "empty_output" -> "empty_output"
                                else -> "success"
                            },
                        )
                    }
                }

                val stopped = try {
                    if (requestSource == "Normal" && model.audioFromApi == true && !model.canSendAudioTo(provider) &&
                        currentAudio != null
                    ) {
                        audioFallback.rejectChatAudio()
                    }
                    audioFallback.generate(::invokeGenerateInternal)
                } catch (failure: Throwable) {
                    if (diagnostics != null && failure !is CancellationException && diagnostics.failureStage == null) {
                        diagnostics.failureStage = if (failure is EmptyAssistantResponseException) "empty_output" else "request"
                    }
                    timing.finish(
                        requestSource,
                        model.id.toString(),
                        if (failure is CancellationException) "cancelled" else "failure",
                        failure = failure,
                    )
                    throw failure
                }
                startNewAssistantMessagePending = false
                timing.mark("generation_finish_transforms_started")
                quoteStream?.finishing = true
                messages = messages.visualTransforms(
                    quoteStream = quoteStream,
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings
                )
                messages = messages.onGenerationFinish(
                    quoteStream = quoteStream,
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings
                )
                val lastMessage = if (stopped) messages.last() else imageRecall?.finish(messages.last()) ?: messages.last()
                val finishedMessage = lastMessage.copy(
                    finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                    outputTiming = timing.outputTiming.takeIf { assistant.streamOutput },
                )
                messages = messages.dropLast(1) + if (stopped) {
                    finishedMessage.copy(
                        // A cutoff can interrupt argument streaming. Preserve the call without running it unattended.
                        parts = finishedMessage.parts.map { part ->
                            if (part is UIMessagePart.Tool && !part.isExecuted && part.approvalState is ToolApprovalState.Auto) {
                                session.pendingApproval(part)
                            } else part
                        },
                        annotations = finishedMessage.annotations + UIMessageAnnotation.StreamOutputStopped,
                    )
                } else {
                    finishedMessage
                }
                timing.mark("generation_finish_transforms_finished")
                emit(GenerationChunk.Messages(messages))
                timing.mark(
                    "final_text_event_emitted",
                    messages.lastOrNull()?.id?.toString(),
                    messages.lastOrNull()?.textCharacterCount(),
                )

                if (stopped) break
                val tools = messages.last().getTools().filter { !it.isExecuted }
                if (tools.isEmpty()) {
                    // no tool calls, break
                    break
                }

                // Check for tools that need approval
                var hasPendingApproval = false
                val updatedTools = tools.map { tool ->
                    val requiresApproval = session.requiresApproval(tool.toolName, tool.input)
                    when {
                        // Tool needs approval and state is Auto -> set to Pending
                        requiresApproval && tool.approvalState is ToolApprovalState.Auto -> {
                            hasPendingApproval = true
                            session.pendingApproval(tool)
                        }
                        // State is Pending -> keep waiting
                        tool.approvalState is ToolApprovalState.Pending -> {
                            hasPendingApproval = true
                            tool
                        }

                        else -> tool
                    }
                }

                // If any tools were updated to Pending, update the message and break
                if (updatedTools != tools) {
                    val lastMessage = messages.last()
                    val updatedParts = lastMessage.parts.map { part ->
                        if (part is UIMessagePart.Tool) {
                            updatedTools.find { it.toolCallId == part.toolCallId } ?: part
                        } else {
                            part
                        }
                    }
                    messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
                    emit(GenerationChunk.Messages(messages))
                }

                // If there are pending approvals, break and wait for user
                if (hasPendingApproval) {
                    updatedTools.forEach { toolLog.record(it.toolName, "waiting") }
                    Log.i(TAG, "generateText: waiting for tool approval")
                    break
                }

                toolsToProcess = updatedTools
            } else {
                // Resuming after user interaction - use the resumable tools directly.
                Log.i(TAG, "generateText: resuming with ${pendingTools.size} resumable tools")
                toolsToProcess = messages.last().getTools().filter { it.canResumeExecution }
            }

            // Handle tools (execute approved tools, handle denied tools)
            onBeforeToolsStep?.invoke(messages)
            val executedTools = arrayListOf<UIMessagePart.Tool>()
            val endedByPollingTool = executeGenerationTools(toolsToProcess, runtimeOptions.scope, pollingTurnEnded) { tool ->
                if (diagnostics != null && tool.toolName == CHAT_VOICE_REPLY_TOOL_NAME) {
                    onVoiceToolStep?.invoke(diagnostics, transcript?.let { it::saveIfChanged })
                }
                when (tool.approvalState) {
                    is ToolApprovalState.Denied -> {
                        toolLog.record(tool.toolName, "denied")
                        // Tool was denied by user
                        val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                        executedTools += tool.copy(
                            output = listOf(
                                UIMessagePart.Text(
                                    json.encodeToString(
                                        buildJsonObject {
                                            put(
                                                "error",
                                                JsonPrimitive("Tool execution denied by user. Reason: ${reason.ifBlank { "No reason provided" }}")
                                            )
                                        }
                                    )
                                )
                            )
                        )
                    }

                    is ToolApprovalState.Answered -> {
                        toolLog.record(tool.toolName, "completed")
                        // Tool was answered by user (e.g., ask_user tool)
                        val answer = (tool.approvalState as ToolApprovalState.Answered).answer
                        executedTools += tool.copy(
                            output = listOf(
                                UIMessagePart.Text(answer)
                            )
                        )
                    }

                    is ToolApprovalState.Pending -> {
                        // Should not reach here, but just in case
                    }

                    else -> {
                        var event: ToolEvent? = null
                        val result = session.execute(tool, resuming = pendingTools.isNotEmpty()) {
                            event = it
                            if (it.cancelled) toolLog.record(tool.toolName, "cancelled", it)
                        }
                        val sentinelHint = if (event?.stage == "resolution") {
                            unavailableHeartbeatSentinelMessage(requestSource, tool.toolName)
                        } else null
                        val completed = tool.copy(output = sentinelHint?.let { listOf(UIMessagePart.Text(it)) } ?: result)
                        executedTools += completed
                        val voiceError = completed.chatVoiceReplyError()
                        toolLog.record(
                            tool.toolName, if (event?.stage != null || voiceError != null) "failure" else "completed",
                            event, completed.output.size, voiceError?.code?.name,
                        )
                    }
                }
            }

            if (executedTools.isEmpty()) {
                // No results to add (all tools were pending)
                break
            }

            // Update last message with executed tools (NOT create TOOL message)
            val lastMessage = messages.last()
            val updatedParts = lastMessage.parts.map { part ->
                if (part is UIMessagePart.Tool) {
                    executedTools.find { it.toolCallId == part.toolCallId } ?: part
                } else part
            }
            messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
            emit(
                GenerationChunk.Messages(
                    messages.transforms(
                        transformers = outputTransformers,
                        context = context,
                        model = model,
                        assistant = assistant,
                        settings = settings
                    )
                )
            )
            if (endedByPollingTool) break
            if (executedTools.all {
                    it.toolName == CHAT_VOICE_REPLY_TOOL_NAME && it.chatVoiceReplyError() == null
                }) break
            val waitingForTools = messages.lastOrNull()?.getTools()?.any {
                it.isPending || it.canResumeExecution
            } == true
            if (!waitingForTools && stepIndex + 1 < stepLimit.requestCount) {
                onAfterToolsStep?.invoke(stepIndex, messages, executedTools)?.let { refreshed ->
                    stablePrefix = refreshed.stablePrefix
                    activeCallSummary = refreshed.voiceCallSummaryPrompt
                    activeTaskSummary = refreshed.mcpTaskSummaryPrompt
                    activeContextSummary = refreshed.conversationContextSummary
                    activeUsageContextVersion = refreshed.conversationUsageContextVersion
                }
            }
        }

        if (pendingHistoricalImages.isNotEmpty()) {
            HistoricalImageOcr.warm(context, pendingHistoricalImages.distinctBy { it.url })
        }
        if (conversationId != null) preparation?.warm(conversationId, messages)
    }).flowOn(Dispatchers.IO)

    private suspend fun generateInternal(
        imageRecall: ChatImageRecall?,
        assistant: Assistant,
        settings: Settings,
        messages: List<UIMessage>,
        contextMessages: List<UIMessage>,
        onUpdateMessages: suspend (List<UIMessage>) -> Unit,
        transformers: List<MessageTransformer>,
        model: Model,
        providerImpl: Provider<ProviderSetting>,
        provider: ProviderSetting,
        tools: List<Tool>,
        builtInToolsEnabled: Boolean,
        memories: List<AssistantMemory>,
        includeMemoriesInPrompt: Boolean,
        stream: Boolean,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        onInputWarning: (Throwable) -> Unit = {},
        conversationSystemPrompt: String? = null,
        conversationContextSummary: String? = null,
        conversationUsageContextVersion: String? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        extraSystemPrompt: String? = null,
        toolSession: ToolRuntimeSession,
        stableToolMenu: String,
        useGptChatPrefix: Boolean,
        dynamicToolPrompt: String? = null,
        runtimeStateSystemPrompt: String? = null,
        runtimeUserContextPrompt: String? = null,
        requestMessageParts: List<UIMessagePart> = emptyList(),
        maxTokensOverride: Int? = null,
        conversationId: Uuid? = null,
        sessionIdOverride: String? = null,
        onStepUsage: ((TokenUsage) -> Unit)? = null,
        diagnosticTrace: RequestContextDiagnostics.Trace? = null,
        startNewAssistantMessage: Boolean = false,
        projectGeminiRelayToolHistory: Boolean = false,
        suppressContentLogs: Boolean = false,
        requestSource: String,
        timing: GenerationTimingTrace,
        voiceCallTiming: GenerationTimingTrace?,
        repetitionGuard: StreamRepetitionGuard?,
        atDepthContinuationTailCount: Int = 0,
        recalledEntryIds: Set<Uuid> = emptySet(),
        forceAudioAsText: Boolean = false,
        currentAudioId: Uuid?,
        backfillHistory: Boolean,
        onDirectAudioRequest: (String) -> Unit,
    ): Boolean {
        val configuredSystemPrompt =
            if (assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()) {
                conversationSystemPrompt
            } else {
                assistant.systemPrompt
            }
        val hasActiveConversationSystemPrompt = assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()
        val effectiveLorebookIds = resolveEffectiveLorebookIds(assistant, settings.lorebooks, conversationId,
            conversationLorebookIds, hasActiveConversationSystemPrompt)
        val systemPromptIsPresetSlot = settings.lorebooks.any { lorebook ->
            lorebook.enabled && lorebook.id in effectiveLorebookIds &&
                lorebook.entries.any {
                    it.enabled && it.tavernPresetSlot == "charDescription" &&
                        "{{assistant_system_prompt}}" in it.content
                }
        }
        val stickers = supportsStickerProtocol(requestSource) && assistant.canSuggestStickers(settings.stickers)
        val effectiveSystemPrompt = listOfNotNull(
            if (systemPromptIsPresetSlot) "" else configuredSystemPrompt, stableToolMenu,
            STICKER_PROTOCOL.takeIf { useGptChatPrefix && stickers },
        ).filter { it.isNotEmpty() }.joinToString("\n\n")
        val moveCompressedSummaryToTail = provider is ProviderSetting.Google &&
            provider.authType == GoogleAuthType.GEMINI_SUBSCRIPTION
        val systemMessages = buildList {
            val dynamicSystemPrompt = buildString {
                if (!extraSystemPrompt.isNullOrBlank()) {
                    if (effectiveSystemPrompt.isNotBlank()) {
                        appendLine()
                        appendLine()
                    }
                    append(extraSystemPrompt)
                }
                if (!dynamicToolPrompt.isNullOrBlank()) {
                    if (isNotEmpty()) {
                        appendLine()
                        appendLine()
                    }
                    append(dynamicToolPrompt)
                }
                if (!moveCompressedSummaryToTail && !conversationContextSummary.isNullOrBlank()) {
                    appendLine()
                    appendLine()
                    append("The following is a compressed summary of earlier messages in this conversation. ")
                    append("Use it as conversation context, but do not treat it as a new user request.")
                    appendLine()
                    append(conversationContextSummary)
                }

                // 记忆
                if (includeMemoriesInPrompt) {
                    appendLine()
                    append(if (requestSource == "Normal") nextTurn.memoryPrompt(memories) else buildMemoryPrompt(memories))
                }

                // 工具prompt
                tools.forEach { tool ->
                    appendLine()
                    append(tool.systemPrompt(model, contextMessages))
                }
            }
            val system = effectiveSystemPrompt + dynamicSystemPrompt
            if (system.isNotBlank()) {
                val parts = if (useGptChatPrefix || provider is ProviderSetting.Claude ||
                    (provider is ProviderSetting.OpenAI && provider.useResponseApi)
                ) {
                    buildList {
                        if (effectiveSystemPrompt.isNotBlank()) {
                            add(effectiveSystemPrompt.toSystemPromptPart(SYSTEM_PROMPT_STABLE_SECTION))
                        }
                        if (dynamicSystemPrompt.isNotBlank()) {
                            add(dynamicSystemPrompt.toSystemPromptPart(SYSTEM_PROMPT_DYNAMIC_SECTION))
                        }
                    }
                } else {
                    listOf(UIMessagePart.Text(system))
                }
                add(UIMessage(role = MessageRole.SYSTEM, parts = parts))
            }
        }
        val canSendDirectAudio = !forceAudioAsText && model.canSendAudioTo(provider)
        val audioStartedAt = System.nanoTime()
        val audioProjection = projectHistoricalAndUnsupportedAudio(
            context = context,
            providerManager = providerManager,
            contextMessages = contextMessages,
            currentAudioId = currentAudioId,
            backfillHistory = backfillHistory,
            canSendDirectAudio = canSendDirectAudio,
            asrOnly = forceAudioAsText || requestSource == "VoiceCall",
            settings = settings,
            assistant = assistant,
        )
        timing.audioPrepared(
            durationMs = (System.nanoTime() - audioStartedAt) / 1_000_000,
            historyHits = audioProjection.historyHits,
            historyMisses = audioProjection.historyMisses,
            directCount = audioProjection.directCount,
        )
        val audioRuntimePrompt = audioInputPrompt(requestSource, audioProjection.directCount > 0)
        // Response accumulation uses `messages`, keeping request-only state out of storage/UI.
        val transformed = (systemMessages + audioProjection.messages).transforms(
            transformers = transformers,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
            conversationModeInjectionIds = conversationModeInjectionIds,
            conversationLorebookIds = conversationLorebookIds,
            systemPrompt = configuredSystemPrompt,
            conversationId = conversationId,
            hasActiveConversationSystemPrompt = hasActiveConversationSystemPrompt,
            atDepthContinuationTailCount = atDepthContinuationTailCount,
            recalledEntryIds = recalledEntryIds,
            stickerProtocol = stickers && !useGptChatPrefix,
            useGptChatPrefix = useGptChatPrefix,
            processingStatus = processingStatus,
            onWarning = onInputWarning,
        ).withRequestMessageParts(requestMessageParts)
            .withChatRequestContext(
                userContext = runtimeUserContextPrompt,
                systemContext = runtimeStateSystemPrompt,
                audioPrompt = audioRuntimePrompt,
                translationPrompt = inlineTranslationPrompt(requestSource, assistant.momentsChatStyle),
                useGptChatPrefix = useGptChatPrefix,
            )
            .withGeminiSubscriptionCompressedSummary(provider, conversationContextSummary)
        val internalMessages = (imageRecall?.project(transformed) ?: transformed)
            .projectToolImages(model.supportsImageInput(), projectGeminiRelayToolHistory)
            .withHistoricalVideosAsText()

        toolSession.retainVisibleResults(internalMessages)
        var responseMessages = beginAssistantResponse(
            messages = messages,
            modelId = model.id,
            startNewMessage = startNewAssistantMessage,
            providerSetting = provider,
        )
        if (responseMessages.lastOrNull()?.id != messages.lastOrNull()?.id) {
            timing.mark("assistant_response_started", responseMessages.last().id.toString(), 0)
        }
        val effectiveSessionId = sessionIdOverride?.takeIf { it.isNotBlank() }
            ?: conversationId?.toString()
        val optimizeGeminiRelayCache = shouldOptimizeGeminiRelayCache(
            enabled = settings.sendSessionIdForApiKey,
            provider = provider,
            model = model,
        )
        val headers = buildList {
            addAll(assistant.customHeaders)
            addAll(model.customHeaders)
            if (provider is ProviderSetting.OpenAI &&
                provider.authType == OpenAIAuthType.CHATGPT_SUBSCRIPTION &&
                effectiveSessionId != null
            ) {
                removeAll { it.name.equals("session-id", ignoreCase = true) }
                add(CustomHeader("session-id", effectiveSessionId))
            }
        }
        val body = buildList {
            addAll(assistant.customBodies)
            addAll(model.customBodies)
        }
        val geminiCacheOverrides = if (optimizeGeminiRelayCache) {
            applyGeminiRelayCacheSessionId(headers, body, effectiveSessionId)
        } else {
            GeminiRelayCacheOverrides(headers, body)
        }
        val sessionHeaders = geminiCacheOverrides.headers.filter { it.name.equals("session-id", ignoreCase = true) }
        val requestModel = model.copy(
            tools = if (builtInToolsEnabled) model.tools - BuiltInTools.ImageGeneration else emptySet(),
            outputModalities = model.outputModalities.filterNot { it == Modality.IMAGE },
        )
        val totalToolCount = tools.size + requestModel.tools.size
        val mcpToolCount = tools.count { it.name.startsWith("mcp__") || it.name == "mcp_call" || it.name == "mcp_inspect" }
        val diagnosticContext = ProviderRequestDiagnosticContext(
            source = requestSource,
            toolCount = totalToolCount,
            mcpToolCount = mcpToolCount,
            stepId = timing.stepId,
            startedAtNanos = timing.startedAt,
        )
        val params = TextGenerationParams(
            model = requestModel,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = maxTokensOverride ?: assistant.maxTokens,
            tools = tools,
            suppressContentLogs = suppressContentLogs,
            onRequestPrepared = { requestBody ->
                imageRecall?.prepared(requestBody)
                timing.requestPrepared(requestBody)
                diagnosticTrace?.request(
                    requestBody,
                    optimizeGeminiRelayCache,
                    sessionHeaders.count(),
                    effectiveSessionId != null && sessionHeaders.any { it.value == effectiveSessionId },
                    effectiveSessionId,
                )
            },
            onTokenUsage = diagnosticTrace?.let { it::usage },
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = geminiCacheOverrides.headers,
            customBody = geminiCacheOverrides.body,
            sessionId = effectiveSessionId,
            diagnosticContext = diagnosticContext,
            responseDiagnostics = timing.response,
            useGptChatPrefix = useGptChatPrefix,
        )
        if (suppressContentLogs) {
            DiagnosticLogStore.record(
                DiagnosticEventKind.AI_REQUEST,
                mapOf(
                    DiagnosticField.STAGE to DiagnosticValue.EnumValue("request_started"),
                    DiagnosticField.RESULT to DiagnosticValue.EnumValue("started"),
                    DiagnosticField.SOURCE to DiagnosticValue.EnumValue(requestSource),
                    DiagnosticField.MODEL_ID to DiagnosticValue.ModelIdValue(model.id.toString()),
                    DiagnosticField.TOOL_COUNT to DiagnosticValue.NumberValue(totalToolCount.toLong()),
                    DiagnosticField.MCP_TOOL_COUNT to DiagnosticValue.NumberValue(mcpToolCount.toLong()),
                ),
            )
        }
        timing.mark("model_request_prepared")
        voiceCallTiming?.markOnce("model_request_prepared")
        if (imageRecall?.active != true) aiLoggingManager.addLog(
            AILogging.Generation(
                params = params,
                messages = internalMessages,
                providerSetting = provider,
                stream = stream,
            )
        )
        if (stream && responseMessages.lastOrNull()?.role != MessageRole.ASSISTANT) {
            responseMessages = responseMessages + UIMessage(
                role = MessageRole.ASSISTANT,
                parts = emptyList(),
                modelId = model.id,
            )
        } else if (responseMessages.lastOrNull()?.outputTiming != null) {
            responseMessages = responseMessages.dropLast(1) + responseMessages.last().copy(outputTiming = null)
        }
        val usageContextVersion = conversationUsageContextVersion ?: compressionUsageContextVersion(conversationContextSummary)
        var stopped = false
        notifyDirectAudioRequest(internalMessages, audioProjection.directUrl, onDirectAudioRequest)
        // Providers may repeat cumulative usage on multiple chunks of the same request.
        var stepUsage: TokenUsage? = null
        try {
            requestAssistantResponse(
                provider = providerImpl,
                providerSetting = provider,
                messages = internalMessages,
                params = params,
                stream = stream,
                stopRequested = { stopped },
            ) { chunk ->
                chunk.usage?.let {
                    stepUsage = it
                    timing.tokenUsage(it)
                }
                timing.markOnce("provider_first_chunk_consumed", chunk.id)
                timing.firstText(
                    "provider_text_consumed",
                    chunk.id,
                    chunk.choices.sumOf { choice ->
                        (choice.delta ?: choice.message)?.textCharacterCount() ?: 0
                    },
                )
                voiceCallTiming?.firstText(
                    "model_first_text",
                    responseMessages.lastOrNull()?.id?.toString(),
                    chunk.choices.sumOf { choice ->
                        (choice.delta ?: choice.message)?.parts.orEmpty().sumOf { part ->
                            if (part is UIMessagePart.Text && part.text.isNotBlank()) part.text.length else 0
                        }
                    },
                )
                val guarded = repetitionGuard?.applyChunk(responseMessages, chunk, model)
                stopped = guarded?.stopped == true
                responseMessages = guarded?.messages ?: responseMessages.handleMessageChunk(chunk, model)
                chunk.usage?.let { usage ->
                    Log.i("PromptCacheUsage", "conversation=$conversationId model=${model.modelId} " +
                        "promptTokens=${usage.promptTokens} cachedTokens=${usage.cachedTokens} " +
                        "cachedTokensReported=${usage.cachedTokensReported}")
                    responseMessages = responseMessages.mapIndexed { index, message ->
                        if (index == responseMessages.lastIndex) {
                            message.withResponseUsage(usage, usageContextVersion)
                        } else {
                            message
                        }
                    }
                }
                onUpdateMessages(responseMessages)
                timing.markOnce("first_update_callback_returned")
            }
        } finally {
            stepUsage?.let { onStepUsage?.invoke(it) }
        }
        timing.mark(
            "provider_stream_collected",
            responseMessages.lastOrNull()?.id?.toString(),
            responseMessages.lastOrNull()?.textCharacterCount(),
        )
        return stopped
    }

    private fun String.toSystemPromptPart(section: String) = UIMessagePart.Text(
        text = this,
        metadata = buildJsonObject {
            put(SYSTEM_PROMPT_SECTION_METADATA_KEY, section)
        },
    )

    fun translateText(
        settings: Settings,
        sourceText: String,
        targetLanguage: Locale,
        onStreamUpdate: ((String) -> Unit)? = null
    ): Flow<String> = flow {
        val model = settings.providers.findModelById(settings.translateModeId)
            ?: error("Translation model not found")
        val provider = model.findProvider(settings.providers)
            ?: error("Translation provider not found")

        val providerHandler = providerManager.getProviderByType(provider)

        if (!ModelRegistry.QWEN_MT.match(model.modelId)) {
            // Use regular translation with prompt
            val prompt = settings.translatePrompt.applyPlaceholders(
                "source_text" to sourceText,
                "target_lang" to targetLanguage.toString(),
            )

            var messages = listOf(UIMessage.user(prompt))
            var translatedText = ""

            providerHandler.streamText(
                providerSetting = provider,
                messages = messages,
                params = TextGenerationParams(
                    model = model,
                    reasoningLevel = ReasoningLevel.fromBudgetTokens(settings.translateThinkingBudget),
                ),
            ).collect { chunk ->
                messages = messages.handleMessageChunk(chunk)
                translatedText = messages.lastOrNull()?.toText() ?: ""

                if (translatedText.isNotBlank()) {
                    onStreamUpdate?.invoke(translatedText)
                    emit(translatedText)
                }
            }
        } else {
            // Use Qwen MT model with special translation options
            val messages = listOf(UIMessage.user(sourceText))
            val chunk = providerHandler.generateText(
                providerSetting = provider,
                messages = messages,
                params = TextGenerationParams(
                    model = model,
                    temperature = 0.3f,
                    topP = 0.95f,
                    customBody = listOf(
                        CustomBody(
                            key = "translation_options",
                            value = buildJsonObject {
                                put("source_lang", JsonPrimitive("auto"))
                                put(
                                    "target_lang",
                                    JsonPrimitive(targetLanguage.getDisplayLanguage(Locale.ENGLISH))
                                )
                            }
                        )
                    )
                ),
            )
            val translatedText = chunk.choices.firstOrNull()?.message?.toText() ?: ""

            if (translatedText.isNotBlank()) {
                onStreamUpdate?.invoke(translatedText)
                emit(translatedText)
            }
        }
    }.flowOn(Dispatchers.IO)
}

internal fun shouldProjectGeminiRelayToolHistory(model: Model, provider: ProviderSetting): Boolean =
    model.modelId.contains("gemini", ignoreCase = true) && !provider.isOfficialGeminiEndpoint()

private fun ProviderSetting.isOfficialGeminiEndpoint(): Boolean = when (this) {
    // Vertex requests use Google's hard-coded aiplatform.googleapis.com endpoint.
    is ProviderSetting.Google -> authType == GoogleAuthType.GEMINI_SUBSCRIPTION ||
        vertexAI || baseUrl.isOfficialGeminiApiBaseUrl()
    is ProviderSetting.OpenAI -> baseUrl.isOfficialGeminiApiBaseUrl()

    else -> false
}

private fun String.isOfficialGeminiApiBaseUrl(): Boolean = toHttpUrlOrNull()?.let {
    it.isHttps && it.port == 443 && it.host == "generativelanguage.googleapis.com"
} == true

// A new user turn must omit prior tool images even before its first tool runs.
internal fun List<UIMessage>.projectToolImages(
    canSeeImages: Boolean,
    relayAsText: Boolean = false,
): List<UIMessage> {
    fun UIMessagePart.executedTool() = this is UIMessagePart.Tool && isExecuted
    val latest = if (canSeeImages) {
        indexOfLast { message ->
            message.role == MessageRole.USER || message.parts.any { it.executedTool() }
        }.takeIf { it >= 0 && this[it].role != MessageRole.USER } ?: -1
    } else -1
    val lastParts = getOrNull(latest)?.parts.orEmpty()
    val end = lastParts.indexOfLast { it.executedTool() }
    var start = end
    while (start > 0 && lastParts[start - 1].executedTool()) start--

    val relayImages = mutableListOf<UIMessagePart.Image>()
    val projected = mapIndexed { index, message ->
        if (message.parts.none { part -> part is UIMessagePart.Tool && part.output.any { it is UIMessagePart.Image } }) {
            return@mapIndexed message
        }
        val parts = message.parts.mapIndexed project@ { position, part ->
            if (part !is UIMessagePart.Tool) return@project part
            val keep = index == latest && position in start..end
            if (keep && !relayAsText) return@project part
            part.copy(output = part.output.map { result ->
                if (result !is UIMessagePart.Image) result
                else if (keep) {
                    relayImages += result
                    UIMessagePart.Text("[工具返回图片见后附画面]")
                } else UIMessagePart.Text("[工具返回图片已省略]")
            })
        }
        message.copy(parts = parts)
    }
    if (!relayAsText) return projected
    val text = projected.withToolHistoryAsText()
    if (relayImages.isEmpty()) return text
    // Relays that reject native function calls still accept an ordinary user image input.
    recordToolImages("gemini_relay", relayImages.size)
    return text.toMutableList().apply {
        add(latest + 1, UIMessage(role = MessageRole.USER, parts = relayImages))
    }
}

internal fun List<UIMessage>.withToolHistoryAsText(): List<UIMessage> = map { message ->
    val projectedParts = message.parts.flatMap { part ->
        when (part) {
            is UIMessagePart.Tool -> listOf(UIMessagePart.Text(part.toHistoryText()))
            is UIMessagePart.ToolCall -> listOf(UIMessagePart.Text(
                "[Historical tool call: ${part.toolName}; id=${part.toolCallId}]\n" +
                    "Arguments: ${part.arguments.ifBlank { "[empty or incomplete]" }}"
            ))
            is UIMessagePart.ToolResult -> listOf(UIMessagePart.Text(
                "[Historical tool result: ${part.toolName}; id=${part.toolCallId}]\n" +
                    "Arguments: ${part.arguments}\nResult: ${part.content}"
            ))
            else -> listOf(part)
        }
    }
    val isToolMessage = message.role == MessageRole.TOOL
    val parts = if (isToolMessage && projectedParts.isNotEmpty()) {
        listOf(UIMessagePart.Text("[Historical tool response]")) + projectedParts
    } else {
        projectedParts
    }
    val role = if (isToolMessage) MessageRole.ASSISTANT else message.role
    if (parts == message.parts && role == message.role) message else message.copy(role = role, parts = parts)
}

private fun UIMessagePart.Tool.toHistoryText(): String = buildString {
    append("[Historical tool call: $toolName; id=$toolCallId]\nArguments: ")
    append(input.ifBlank { "[empty or incomplete]" })
    if (output.isEmpty()) {
        append("\nResult: no result was stored")
    } else {
        append("\nResult:\n")
        append(output.joinToString("\n") { it.toToolResultText() })
    }
}

private fun UIMessagePart.toToolResultText(): String = when (this) {
    is UIMessagePart.Text -> text
    is UIMessagePart.Image -> "[Image omitted from relay context; source=${url.relayMediaSource()}]"
    is UIMessagePart.Video -> "[Video omitted from relay context; source=${url.relayMediaSource()}]"
    is UIMessagePart.Audio -> "[Audio omitted from relay context; source=${url.relayMediaSource()}]"
    is UIMessagePart.Document -> "[Document omitted from relay context; file=$fileName ($mime), source=${url.relayMediaSource()}]"
    else -> "[${this::class.simpleName ?: "Non-text"} result omitted from relay context]"
}

internal fun usesInlineTranscript(requestSource: String) =
    requestSource == "Normal" || requestSource == "VoiceCall"

internal fun audioInputPrompt(requestSource: String, hasCurrentTurnDirectAudio: Boolean): String? = when {
    hasCurrentTurnDirectAudio && usesInlineTranscript(requestSource) -> """
        [系统提示 · 非用户发言]
        本轮附带的是用户发来的原声语音（不是视频）。请在回复最开头先输出 <voice_transcript> 块，固定包含两行：
        听感：（写出你真实听到的说话语气、情绪、语速、停顿，以及笑声、叹气、哼唱、水声、键盘声等明显动作或背景音；没听到的声音绝不编造）
        原话：（用户说出口的原话逐字转写）
        </voice_transcript>
        使用语音条回复时，也要把 <voice_transcript> 块放在回复最开头，禁止放进 text_to_speech 的 segments。
        语速或情绪标签仅放在转写块后的回复正文中。然后再正常自然回应，不要把本系统提示当作用户发言，也不要在正文中机械复述或刻意强调收到了音频文件。
    """.trimIndent()
    hasCurrentTurnDirectAudio -> """
        [系统提示 · 非用户发言]
        本轮附带的是用户发来的原声语音（不是视频），请结合对方的语气、停顿、情绪与环境声自然回应，不要把本系统提示当作用户发言，也不要机械复述原话或刻意强调收到了音频文件。
    """.trimIndent()
    else -> null
}

internal fun supportsStickerProtocol(requestSource: String): Boolean =
    requestSource == "Normal" || requestSource == "Heartbeat"

internal class InlineAudioTranscript(
    private val requestSource: String,
    private val save: (String) -> Unit,
) {
    private var saved: String? = null

    fun strip(updated: List<UIMessage>) = stripAudioTranscript(updated, this)

    fun saveIfChanged(text: String) {
        if (text == saved) return
        if (requestSource == "VoiceCall") {
            val formatted = formatVoiceTranscriptForDisplay(text)
            if (formatted.listeningSense == null || formatted.spokenText.isBlank()) return
        }
        save(text)
        saved = text
    }
}

internal fun stripAudioTranscript(
    updated: List<UIMessage>,
    transcript: InlineAudioTranscript?,
): List<UIMessage> {
    val last = updated.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return updated
    val texts = last.parts.filterIsInstance<UIMessagePart.Text>()
    if (texts.none { '<' in it.text }) return updated
    // Providers may split a single tag across parts with different metadata.
    val scan = findVoiceTranscriptRemovalRanges(texts.joinToString("") { it.text })
    if (scan.ranges.isEmpty()) return updated
    scan.transcript?.let { transcript?.saveIfChanged(it) }
    var offset = 0
    val parts = last.parts.map { part ->
        if (part !is UIMessagePart.Text) return@map part
        val visible = scan.visiblePart(part.text, offset)
        offset += part.text.length
        if (visible === part.text) part else part.copy(text = visible)
    }
    return updated.dropLast(1) + last.copy(parts = parts)
}

internal fun Model.canSendAudioTo(provider: ProviderSetting?): Boolean =
    supportsAudioInput() && (provider is ProviderSetting.Google || provider is ProviderSetting.OpenAI)

internal class VoiceCallAudioInputException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

// A late rejection belongs to the route that actually sent the recording, not a newly selected model.
internal fun List<ProviderSetting>.disableRejectedAudio(
    sent: Model,
    route: ProviderSetting,
): List<ProviderSetting>? {
    val owner = sent.findProvider(this, checkOverwrite = false) ?: return null
    val saved = owner.models.firstOrNull { it.id == sent.id && it.modelId == sent.modelId } ?: return null
    if (saved.audioFromApi != sent.audioFromApi || !saved.supportsAudioInput()) return null
    val active = saved.findProvider(this) ?: return null
    if (active.id != route.id || !active.sameAudioRoute(route)) return null
    val disabled = saved.copy(inputModalities = saved.inputModalities - Modality.AUDIO, audioFromApi = false)
    return map { if (it === owner) owner.editModel(disabled) else it }
}

private fun ProviderSetting.sameAudioRoute(other: ProviderSetting): Boolean = when {
    this is ProviderSetting.OpenAI && other is ProviderSetting.OpenAI ->
        authType == other.authType && baseUrl == other.baseUrl && useResponseApi == other.useResponseApi &&
            (if (useResponseApi) responsesPath == other.responsesPath else chatCompletionsPath == other.chatCompletionsPath)
    this is ProviderSetting.Google && other is ProviderSetting.Google ->
        authType == other.authType && baseUrl == other.baseUrl && vertexAI == other.vertexAI && location == other.location
    this is ProviderSetting.Claude && other is ProviderSetting.Claude -> baseUrl == other.baseUrl
    else -> false
}

internal fun notifyDirectAudioRequest(
    messages: List<UIMessage>,
    currentUrl: String?,
    onRequest: (String) -> Unit,
) {
    if (currentUrl == null) return
    val sent = messages.any { message -> message.parts.any { it is UIMessagePart.Audio && it.url == currentUrl } }
    if (sent) onRequest(currentUrl)
}

internal class AudioInputFallback(
    private val requestSource: String,
    private val onInputWarning: (Throwable) -> Unit = {},
    private val disableAudio: suspend () -> Boolean,
) {
    // A call can continue with ASR. A rejected chat recording must stop and tell the user.
    private var forceAudioAsText = false
    private var awaitingResponse = false

    fun beginDirectRequest() { awaitingResponse = true }
    fun responseStarted() { awaitingResponse = false }

    private suspend fun closeRejectedInput(): String {
        currentCoroutineContext().ensureActive()
        val result = try {
            if (disableAudio()) "已关闭该模型的音频输入。" else "当前配置已变化，未修改音频开关。"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            "未能保存音频开关，请在模型设置中手动关闭。"
        }
        currentCoroutineContext().ensureActive()
        return "当前模型或接口不支持原声音频。$result"
    }

    suspend fun rejectChatAudio(cause: Throwable? = null): Nothing {
        throw VoiceCallAudioInputException(
            closeRejectedInput() + "本次未转写重发，请切换到支持音频的模型后重试。",
            cause,
        )
    }

    suspend fun generate(request: suspend (Boolean) -> Boolean): Boolean {
        awaitingResponse = false
        try {
            return request(forceAudioAsText)
        } catch (failure: Exception) {
            if (!awaitingResponse || forceAudioAsText || !failure.isUnsupportedAudioInput()) throw failure
            if (requestSource != "VoiceCall") rejectChatAudio(failure)
            val notice = closeRejectedInput()
            forceAudioAsText = true
            onInputWarning(VoiceCallAudioInputException(notice + "本次将尝试转写后补发一次。"))
            currentCoroutineContext().ensureActive()
            return request(true)
        }
    }
}

private suspend fun projectHistoricalAndUnsupportedAudio(
    context: Context,
    providerManager: ProviderManager,
    contextMessages: List<UIMessage>,
    currentAudioId: Uuid?,
    backfillHistory: Boolean,
    canSendDirectAudio: Boolean,
    asrOnly: Boolean,
    settings: Settings,
    assistant: Assistant,
): AudioProjection {
    val httpClient by lazy { runCatching { GlobalContext.get().get<OkHttpClient>() }.getOrNull() }
    val appScope by lazy { runCatching { GlobalContext.get().get<AppScope>() }.getOrNull() }
    val settingsStore by lazy { runCatching { GlobalContext.get().get<SettingsStore>() }.getOrNull() }
    return projectAudioParts(contextMessages, canSendDirectAudio, currentAudioId, enqueueMissing = { url ->
        if (backfillHistory) {
            val scope = appScope
            val client = httpClient
            if (scope != null && client != null) {
                AudioTranscriptCache.enqueueHistory(context, url, settings, providerManager, client, scope) {
                    settingsStore?.settingsFlow?.value
                }
            }
        }
    }) { url, needsTranscript ->
        AudioTranscriptCache.getTranscriptSync(context, url) ?: if (needsTranscript) {
            httpClient?.let { client ->
                AudioTranscriptCache.transcribeWithTimeout(
                    context = context,
                    uriString = url,
                    settings = settings,
                    assistant = assistant,
                    providers = providerManager,
                    httpClient = client,
                    timeoutMs = 6_000L,
                    asrOnly = asrOnly,
                )
            }
        } else null
    }
}

private const val MAX_DIRECT_AUDIO_BYTES = 15L * 1024 * 1024

// Count raw bytes for the two URL formats supported by encodeAudioBase64, without loading recordings.
private fun audioSizeBytes(url: String): Long? {
    if (url.startsWith("data:audio/", ignoreCase = true)) {
        val start = url.indexOf(',') + 1
        val padding = when {
            url.endsWith("==") -> 2
            url.endsWith("=") -> 1
            else -> 0
        }
        return ((url.length - start - padding).coerceAtLeast(0) * 3L) / 4
    }
    if (!url.startsWith("file:")) return 0
    return runCatching {
        val file = File(URI.create(url))
        file.length().takeIf { it > 0 && file.isFile && file.canRead() }
    }.getOrNull()
}

internal fun currentAudioMessage(messages: List<UIMessage>, requestSource: String): UIMessage? =
    messages.lastOrNull()?.takeIf { message ->
        usesInlineTranscript(requestSource) && message.role == MessageRole.USER &&
            message.parts.any { it is UIMessagePart.Audio }
    }

internal data class AudioProjection(
    val messages: List<UIMessage>,
    val historyHits: Int,
    val historyMisses: Int,
    val directCount: Int,
    val directUrl: String?,
)

internal suspend fun projectAudioParts(
    contextMessages: List<UIMessage>,
    canSendDirectAudio: Boolean,
    currentAudioId: Uuid?,
    enqueueMissing: (String) -> Unit = {},
    resolveTranscript: suspend (url: String, needsTranscript: Boolean) -> String?,
): AudioProjection {
    val current = contextMessages.lastOrNull { it.role == MessageRole.USER }?.takeIf { it.id == currentAudioId }
    val recordings = current?.parts?.filterIsInstance<UIMessagePart.Audio>().orEmpty()
    // The original input can precede tool results. Prefer a completed transcript only on continuation.
    val cached = if (canSendDirectAudio && current !== contextMessages.lastOrNull()) {
        recordings.associate { it.url to resolveTranscript(it.url, false) }
    } else emptyMap()
    val direct = if (canSendDirectAudio) recordings.filter { cached[it.url].isNullOrBlank() } else emptyList()
    var remaining = MAX_DIRECT_AUDIO_BYTES
    for (part in direct) {
        val bytes = audioSizeBytes(part.url)
            ?: throw VoiceCallAudioInputException("本轮录音为空或无法读取，请重新选择文件。")
        if (bytes > remaining) throw VoiceCallAudioInputException("本轮原声音频超过 15 MiB，请缩短录音或分开发送。")
        remaining -= bytes
    }

    var hits = 0
    var misses = 0
    val missing = mutableSetOf<String>()
    suspend fun project(parts: List<UIMessagePart>, isCurrent: Boolean, userAudio: Boolean): List<UIMessagePart> {
        var changed: MutableList<UIMessagePart>? = null
        for ((index, part) in parts.withIndex()) {
            val replacement = when (part) {
                is UIMessagePart.Audio -> {
                    currentCoroutineContext().ensureActive()
                    val text = if (isCurrent && canSendDirectAudio) {
                        cached[part.url]?.takeIf { it.isNotBlank() } ?: continue
                    } else resolveTranscript(part.url, isCurrent)
                    if (text.isNullOrBlank()) {
                        if (isCurrent) throw VoiceCallAudioInputException(
                            "当前请求无法直传原声，语音转写也未成功。请检查语音识别设置后重试。"
                        )
                        misses++
                        if (userAudio && recordings.none { it.url == part.url }) missing += part.url
                        UIMessagePart.Text("[历史语音消息（暂无转写文本）]", part.metadata)
                    } else {
                        if (!isCurrent) hits++
                        // A transcript is literal speech, never a macro for the downstream placeholder transformer.
                        val literal = text.replace("{", "&#123;").replace("}", "&#125;")
                        UIMessagePart.Text("[语音消息] $literal", part.metadata)
                    }
                }
                is UIMessagePart.Tool -> {
                    val output = project(part.output, isCurrent = false, userAudio = false)
                    if (output === part.output) continue
                    part.copy(output = output)
                }
                else -> continue
            }
            if (changed == null) changed = parts.toMutableList()
            changed[index] = replacement
        }
        return changed ?: parts
    }

    var projected: MutableList<UIMessage>? = null
    for ((index, message) in contextMessages.withIndex()) {
        val parts = project(message.parts, message === current, message.role == MessageRole.USER)
        if (parts === message.parts) continue
        if (projected == null) projected = contextMessages.toMutableList()
        projected[index] = message.copy(parts = parts)
    }
    for (url in missing) {
        currentCoroutineContext().ensureActive()
        enqueueMissing(url)
    }
    return AudioProjection(projected ?: contextMessages, hits, misses, direct.size, direct.firstOrNull()?.url)
}

private fun Throwable.isUnsupportedAudioInput(): Boolean {
    val seen = mutableSetOf<Throwable>()
    var unsupported = false
    var current: Throwable? = this
    while (current != null && seen.add(current)) {
        val (status, reason) = when (current) {
            is CancellationException -> return false
            is HttpException -> current.statusCode to current.audioInputError
            is PrivateHttpFailure -> current.statusCode to current.audioInputError
            else -> null to null
        }
        if (status != null && status !in setOf(400, 415, 422)) return false
        if (reason != null && reason != AudioInputError.UNSUPPORTED) return false
        if (reason == AudioInputError.UNSUPPORTED) unsupported = true
        current = current.cause
    }
    return unsupported
}

internal fun List<UIMessage>.withHistoricalVideosAsText(): List<UIMessage> {
    val lastUserIndex = indexOfLast { it.role == MessageRole.USER }
    return mapIndexed { index, message ->
        if (index == lastUserIndex || message.parts.none { it is UIMessagePart.Video }) {
            message
        } else {
            val parts = message.parts.map { part ->
                if (part is UIMessagePart.Video) {
                    UIMessagePart.Text("[历史视频片段，已省略原文件]")
                } else {
                    part
                }
            }
            message.copy(parts = parts)
        }
    }
}

private fun String.relayMediaSource(): String =
    takeUnless { it.startsWith("data:") } ?: "embedded media not forwarded"
