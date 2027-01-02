package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.voice.supportsVoiceCallImages

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.tools.withSearchToolsEnabled
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.MessageQuote
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.ai.util.GenerationResponseDiagnostics
import me.rerere.ai.util.GenerationTimingTrace
import me.rerere.ai.util.safeFailureDiagnostic
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.compressionUsageContextVersion
import me.rerere.rikkahub.data.ai.GenerationHandler
import me.rerere.rikkahub.data.ai.audioInputExplanation
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.chatImageReferenceMessages
import me.rerere.rikkahub.data.ai.tools.ChatImageRecall
import me.rerere.rikkahub.data.ai.tools.bindImageQuote
import me.rerere.rikkahub.data.ai.gemini.HistoricalImageOcr
import me.rerere.rikkahub.data.voice.supportsImageInput
import me.rerere.rikkahub.data.ai.tools.REQUEST_VOICE_CALL_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.runtime.ExecutionScope
import me.rerere.rikkahub.data.ai.tools.runtime.ToolRuntimeOptions
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.chatInputTransformers
import me.rerere.rikkahub.data.ai.transformers.HeartbeatVoiceCallContextTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.MessageQuoteInputTransformer
import me.rerere.rikkahub.data.ai.transformers.MessageQuoteOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.local.LocalBuildIntegration
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.copyWithForkedFiles
import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.db.entity.RecycleBinEntry
import me.rerere.rikkahub.data.favorite.NodeFavoriteAdapter
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.withCompressionUndoSnapshotFrom
import me.rerere.rikkahub.data.model.CompressionMemoryUndoChange
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.emergentMemoryTarget
import me.rerere.rikkahub.data.voice.VOICE_CALL_UNAVAILABLE_MESSAGE
import me.rerere.rikkahub.data.voice.ChatVoiceReplyMaterializer

import me.rerere.rikkahub.data.voice.chatVoiceReply
import me.rerere.rikkahub.data.voice.withEditedChatVoiceReplyText
import me.rerere.rikkahub.data.voice.updateChatVoiceReplySegment
import me.rerere.common.android.DiagnosticField
import me.rerere.rikkahub.data.voice.AudioTranscriptCache
import me.rerere.rikkahub.data.ai.usesInlineTranscript
import me.rerere.rikkahub.data.voice.VoiceCallVisualSendStatus
import me.rerere.rikkahub.data.voice.voiceCallRecord
import me.rerere.rikkahub.data.voice.standaloneVoiceCallRecord
import me.rerere.rikkahub.data.voice.withStandaloneVoiceCallSummary
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskReplySource
import me.rerere.rikkahub.data.mcp.snapshotMcpTaskForFork
import me.rerere.rikkahub.data.mcp.standaloneMcpTaskRecord
import me.rerere.rikkahub.data.mcp.withMcpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskSummaryPrompt
import me.rerere.rikkahub.data.voice.voiceCallSummaryPrompt
import me.rerere.rikkahub.data.ai.prompts.buildVoiceCallAudioTagPrompt
import me.rerere.rikkahub.data.voice.consumePendingVoiceCallEndedEvent
import me.rerere.rikkahub.data.voice.effectiveVoiceWorldbook
import me.rerere.rikkahub.data.voice.VoiceCallSpeechSource
import me.rerere.rikkahub.data.voice.VoiceCallAudioTagMode
import me.rerere.rikkahub.data.voice.forVoiceCallProvider
import me.rerere.rikkahub.data.voice.withoutVoiceCallAudioTagsForNormalContext
import me.rerere.rikkahub.data.voice.sanitizeVoiceCallTextForTranslation
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.scopeArchivedQuotes
import me.rerere.rikkahub.data.model.momentPersonaName
import me.rerere.rikkahub.data.model.momentScopeId
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.model.regenerationFollowsPollingReply
import me.rerere.rikkahub.data.model.personaScopeId
import me.rerere.rikkahub.data.model.MemoryScope
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.model.toInitialMessageNodes
import me.rerere.rikkahub.data.repository.AssistantAlbumImage
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.MomentAuthor
import me.rerere.rikkahub.data.repository.MomentEntry
import me.rerere.rikkahub.data.repository.MomentRepository
import me.rerere.rikkahub.data.repository.AnonymousQuestionRepository
import me.rerere.rikkahub.data.repository.AnonymousQuestionEntry
import me.rerere.rikkahub.utils.applyPlaceholders
import me.rerere.rikkahub.utils.NotificationUtil
import me.rerere.rikkahub.utils.sendNotification
import me.rerere.rikkahub.utils.cancelNotification
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.tts.provider.isElevenLabsV4Family
import kotlin.uuid.Uuid

private const val TAG = "ChatService"
private const val VOICE_CALL_SYSTEM_PROMPT_COMMON = """
你正在语音通话模式中回复用户。
不要再次发起、邀请、请求或切换到另一通语音通话，也不要调用 request_voice_call、generate_image 或 text_to_speech 工具。
如果用户的表达暗示想打电话，只需在当前通话中继续回应，不要把它当成新的拨号请求。
请像真实电话聊天一样自然、简短、连贯地说话。
每一句都尽量短，适合一句一句朗读。
每一句都必须用句号、问号或感叹号结束。
只回答当前最需要回应的内容，通常使用一个短段落；内容已经完整时立即结束，不要为了凑长度继续展开。
不使用 Markdown 表格，不写长列表。
如果需要解释复杂问题，分成几个容易朗读的小块。
一次最多问用户一个问题。
不要使用任何表情、emoji 或颜文字。
不要输出贴纸、表情包、颜文字、ASCII 表情或类似“(≧▽≦)”的符号组合。
任何 emoji、颜文字、表情包文本都会被系统硬性删除。
"""

private val VOICE_CALL_ACTIVE_TOOL_STATUS = """
    Voice-call state: ACTIVE. The call is connected.
    Follow the current voice-call system instructions for audio-tag output. Do not invent a second
    tag policy in this tool result.
""".trimIndent()

private const val PROACTIVE_VOICE_CALL_SYSTEM_PROMPT = """
你可以使用 request_voice_call 工具主动邀请用户进行语音通话。
只在实时说话明显比继续打字更自然、更有帮助时发起来电，不要频繁使用，也不要为了制造效果而来电。
调用时给出一句简短、自然的来电理由，不要在正文里假装电话已经接通。
如果用户接听，立即用一句简短自然的话开始通话，并继续遵守语音通话的简短口语风格。
如果用户拒接或未接，尊重结果，不要立刻再次发起，也不要责备或施压。
"""

private const val ANONYMOUS_QUESTION_SYSTEM_PROMPT = """
    Anonymous question-box rules:
    All questions and answers in the anonymous question box are anonymous.
    Do not infer, identify, name, or claim to know who asked a question or wrote an answer.
    When you publish an anonymous question, do not reveal your identity, persona name, or that you authored it.
    Never include identity clues in an anonymous question, answer, or comment.
"""

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
    val suggestedContextTokens: Int? = null,
)

data class GenerationDoneEvent(
    val conversationId: Uuid,
    val requestMode: ChatRequestMode,
)

enum class ChatErrorSolution {
    CheckTitleModelSettings,
    CompressContext,
}

private val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        MessageQuoteOutputTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )
}

data class CompressionMemoryNotice(
    val conversationId: Uuid,
    val longAdded: Int,
    val longUpdated: Int,
    val emergentAdded: Int,
    val emergentUpdated: Int,
) {
    val hasChanges: Boolean
        get() = longAdded + longUpdated + emergentAdded + emergentUpdated > 0
}

internal fun conversationToolPrompt(assistant: Assistant): String? = listOfNotNull(
    PROACTIVE_VOICE_CALL_SYSTEM_PROMPT.trimIndent().takeIf { LocalToolOption.VoiceCall in assistant.localTools },
    ANONYMOUS_QUESTION_SYSTEM_PROMPT.takeIf { assistant.anonymousQuestionBoxEnabled },
).joinToString("\n\n").takeIf { it.isNotBlank() }

class ChatService(
    private val unreadTracker: UnreadConversationTracker,
    private val context: Application,
    private val appScope: AppScope,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val generationHandler: GenerationHandler,
    private val templateTransformer: TemplateTransformer,
    private val providerManager: ProviderManager,
    private val chatToolFactory: ChatToolFactory,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val momentRepository: MomentRepository,
    private val anonymousQuestionRepository: AnonymousQuestionRepository,
    private val chatVoiceReplyMaterializer: ChatVoiceReplyMaterializer,
    private val skillManager: SkillManager,
) {
    // 统一会话管理
    private val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
    private val callFinalizations = VoiceCallFinalizations(appScope)
    private val taskSummaryJobs = McpTaskSummaryJobs()
    val compressingMcpTaskIds: StateFlow<Set<String>> = taskSummaryJobs.taskIds
    private val _sessionsVersion = MutableStateFlow(0L)
    private val conversationPersistence = ConversationPersistence(conversationRepo, filesManager, ::acquireSession, unreadTracker)
    private val compressionDiagnostics = ConversationCompressionDiagnosticsRecorder()
    private val compressionMemoryWriter by lazy {
        CompressionMemoryWriter(
            settingsStore, conversationRepo, memoryRepository, providerManager, appScope,
            ::bindEmergentMemoryLorebook,
        ) { conversationId, bookId ->
            conversationPersistence.updateStoredConversation(conversationId, metadataOnly = true) { latest -> latest.copy(lorebookIds = latest.lorebookIds - bookId) }
        }
    }

    // 错误状态
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
        suggestedContextTokens: Int? = null,
    ) {
        if (error is CancellationException) return
        _errors.update {
            it + ChatError(
                title = title, error = error, conversationId = conversationId, solution = solution,
                suggestedContextTokens = suggestedContextTokens,
            )
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    // 生成完成流
    private val _generationDoneFlow = MutableSharedFlow<GenerationDoneEvent>()
    val generationDoneFlow: SharedFlow<GenerationDoneEvent> = _generationDoneFlow.asSharedFlow()

    private val _compressionMemoryNoticeFlow = MutableSharedFlow<CompressionMemoryNotice>(extraBufferCapacity = 8)
    val compressionMemoryNoticeFlow: SharedFlow<CompressionMemoryNotice> = _compressionMemoryNoticeFlow.asSharedFlow()

    // 前台状态管理
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> {
                _isForeground.value = true
            }
            Lifecycle.Event.ON_STOP -> {
                _isForeground.value = false
                startBackgroundGenerationIfNeeded()
            }
            else -> {}
        }
    }

    init {
        // 添加生命周期观察者
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
    }

    fun cleanup() = runCatching {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        sessions.values.forEach { it.cleanup() }
        sessions.clear()
    }

    // ---- Session 管理 ----

    private fun createSession(id: Uuid): ConversationSession {
        val settings = settingsStore.settingsFlow.value
        lateinit var session: ConversationSession
        session = ConversationSession(
            id = id,
            initial = Conversation.ofId(id = id, assistantId = settings.getCurrentAssistant().id),
            scope = appScope,
            onIdle = {
                if (sessions.evictIdle(session)) _sessionsVersion.value++
            },
        )
        _sessionsVersion.value++
        return session
    }

    private fun getOrCreateSession(conversationId: Uuid): ConversationSession =
        sessions.computeIfAbsent(conversationId, ::createSession)

    private fun acquireSession(id: Uuid) = sessions.acquireSession(id, ::createSession)

    fun addConversationReference(conversationId: Uuid) {
        acquireSession(conversationId)
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessions[conversationId]?.release()
    }

    private fun launchWithConversationReference(
        conversationId: Uuid,
        block: suspend () -> Unit
    ): Job = appScope.launch(Dispatchers.IO) {
        val session = acquireSession(conversationId)
        session.releaseAfter {
            try {
                session.initializeState {
                    conversationPersistence.loadPersistedConversation(session, allowPartial = true) ?: session.state.value
                }
                if (!session.deleted) block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                addError(error, conversationId)
            }
        }
    }

    // ---- 对话状态访问 ----

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> {
        return getOrCreateSession(conversationId).state
    }


    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> {
        val session = sessions[conversationId] ?: return flowOf(null)
        return session.generationJob
    }

    internal fun autoCompressionProgress(id: Uuid): StateFlow<AutoCompressionProgress?> =
        getOrCreateSession(id).autoCompressionProgress

    internal fun compressionCompleted(id: Uuid): SharedFlow<Int> =
        getOrCreateSession(id).compressionCompleted

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        val session = sessions[conversationId] ?: return MutableStateFlow(null)
        return session.processingStatus
    }

    internal fun conversationForDiagnostics(conversationId: Uuid): Conversation? =
        sessions[conversationId]?.initializedConversation()

    internal fun pendingUserNode(conversationId: Uuid): StateFlow<MessageNode?> =
        getOrCreateSession(conversationId).pendingUserNode

    private val storageMaintenance = Mutex()

    internal suspend fun <T> whileChatIdle(block: suspend () -> T): T = storageMaintenance.withLock {
        generationHandler.maintenance.whileIdle {
            if (sessions.values.any { it.getJob()?.isCompleted == false }) throw StorageBusyException()
            block()
        }
    }

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> {
        return _sessionsVersion.flatMapLatest {
            val currentSessions = sessions.values.toList()
            if (currentSessions.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(currentSessions.map { s ->
                    s.generationJob.map { job -> s.id to job }
                }) { pairs ->
                    pairs.filter { it.second != null }.toMap()
                }
            }
        }
    }

    // ---- 初始化对话 ----

    suspend fun initializeConversation(conversationId: Uuid, initialAssistantId: Uuid? = null) {
        val session = acquireSession(conversationId)
        session.releaseAfter {
            session.initializeState {
                val conversation = conversationPersistence.loadPersistedConversation(session, allowPartial = true)
                if (conversation != null) {
                    settingsStore.updateAssistant(conversation.assistantId)
                    conversation
                } else {
                    // 新建对话, 并添加预设消息
                    val currentSettings = settingsStore.settingsFlowRaw.first()
                    val assistant = initialAssistantId?.let(currentSettings::getAssistantById)
                        ?: currentSettings.getCurrentAssistant()
                    Conversation.ofId(
                        id = conversationId,
                        assistantId = assistant.id,
                        newConversation = true
                    ).copy(messageNodes = assistant.toInitialMessageNodes()).withInitialCompressionTimeMode(assistant)
                }
            }
        }
    }

    // ---- 发送消息 ----

    internal fun sendMessage(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
        requestMode: ChatRequestMode = ChatRequestMode.Normal,
        includeVoiceCallConnectedEvent: Boolean = false,
        requestMessagePartsProvider: (suspend () -> List<UIMessagePart>)? = null,
        voiceCallArchiveImageBytesProvider: (suspend () -> List<ByteArray>)? = null,
        onVoiceCallArchiveImagesSaved: (() -> Unit)? = null,
        onVoiceCallVisualSendStatus: ((VoiceCallVisualSendStatus) -> Unit)? = null,
        voiceCallInputTiming: GenerationTimingTrace? = null,
        quote: MessageQuote? = null,
        stickers: List<Sticker> = emptyList(),
        call: VoiceCallSpeechSource? = null,
        onInputRejected: (() -> Unit)? = null,
    ) {
        if (stickers.isEmpty() && content.isEmptyInputMessage() && quote?.image == null) return

        val timing = if (requestMode == ChatRequestMode.VoiceCall && answer) {
            voiceCallInputTiming ?: GenerationTimingTrace("voice_call:$conversationId")
        } else null
        timing?.mark("send_requested")
        val session = acquireSession(conversationId)
        session.releaseAfter {
            val inputParts = if (quote?.image != null && content.isEmptyInputMessage()) {
                listOf(UIMessagePart.Text("看看这张图片。"))
            } else content
            val outgoing = UIMessage(role = MessageRole.USER, parts = inputParts, quote = quote)
            val nodeId = Uuid.random()
            val pending = if (requestMode == ChatRequestMode.Normal) {
                MessageNode(id = nodeId, messages = listOf(outgoing.withUserStickers(stickers)))
            } else null
            val closingRecord = callFinalizations.pendingRecord(conversationId)
            val previousJob = session.getJob()
            previousJob?.cancel()

            val job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                timing?.mark("send_worker_started")
                try {
                    previousJob?.join()
                    closingRecord?.join()
                    // The job is registered before start. New work waits for any ongoing cleanup.
                    storageMaintenance.withLock { }
                    timing?.mark("conversation_initialize_started")
                    initializeConversation(conversationId)
                    timing?.mark("conversation_initialize_finished")
                    timing?.mark("send_state_started")
                    var notifyEndedEvent = false
                    val conversationBeforeSend = session.state.value
                    val boundQuote = if (quote?.image != null) {
                        require(requestMode == ChatRequestMode.Normal)
                        conversationBeforeSend.withSelectedImage(quote).bindImageQuote(quote, filesManager.appFilesDir)
                    } else quote

                    timing?.mark("send_state_finished")
                    timing?.mark("send_settings_started")
                    val settings = settingsStore.settingsFlow.first()
                    val assistant = settings.getAssistantById(conversationBeforeSend.assistantId)
                        ?: settings.getCurrentAssistant()
                    timing?.mark("send_settings_finished")
                    timing?.mark("user_input_preprocess_started")
                    val processedContent = preprocessUserInputParts(inputParts, assistant)
                    timing?.mark("user_input_preprocess_finished")

                    val voiceCallImageAnnotations = if (requestMode == ChatRequestMode.VoiceCall) {
                        val imageBytes = voiceCallArchiveImageBytesProvider?.invoke().orEmpty()
                        try {
                            filesManager.createChatFilesByByteArrays(
                                byteArrays = imageBytes,
                                displayName = "voice-call-screenshot.jpg",
                                mimeType = "image/jpeg",
                            ).map { uri ->
                                UIMessageAnnotation.VoiceCallImageAttachment(uri.toString())
                            }
                        } finally {
                            imageBytes.forEach { it.fill(0) }
                        }
                    } else emptyList()

                    // 添加消息到列表
                    val userMessage = if (pending != null && processedContent == inputParts && boundQuote === quote) {
                        pending.currentMessage
                    } else {
                        outgoing.copy(parts = processedContent, quote = boundQuote, annotations = voiceCallImageAnnotations).withUserStickers(stickers)
                    }
                    timing?.mark("user_message_save_started", userMessage.id.toString())
                    try {
                        val node = MessageNode(id = nodeId, messages = listOf(userMessage))
                        if (requestMode == ChatRequestMode.VoiceCall) call?.includeUser(userMessage.id)
                        conversationPersistence.appendUserMessage(conversationId, node) { latest ->
                            val consumption = if (answer && requestMode == ChatRequestMode.Normal) latest.consumePendingVoiceCallEndedEvent() else null
                            notifyEndedEvent = consumption?.shouldNotifyModel == true
                            consumption?.conversation ?: latest
                        }
                    } catch (error: Exception) {
                        filesManager.deleteChatFiles(voiceCallImageAnnotations.map { it.uri.toUri() })
                        throw error
                    }
                    if (pending != null) session.pendingUserNode.compareAndSet(pending, null)
                    onVoiceCallArchiveImagesSaved?.invoke()
                    timing?.mark("user_message_save_finished", userMessage.id.toString())
                    timing?.mark("user_message_hook_started")
                    LocalBuildIntegration.onUserMessageSent(
                        context = context,
                        message = userMessage,
                        assistantId = conversationBeforeSend.assistantId,
                    )
                    timing?.mark("user_message_hook_finished")
                    val audioUrls = userMessage.parts.filterIsInstance<UIMessagePart.Audio>().map { it.url }.distinct()
                    // Generation owns the transcript until it finishes. Starting ASR here races the direct request.
                    val deferTranscriptForInlineTag = answer && usesInlineTranscript(requestMode.name)
                    if (deferTranscriptForInlineTag && audioUrls.isNotEmpty()) {
                        audioUrls.forEach(AudioTranscriptCache::markWaitingForAi)
                    } else if (audioUrls.isNotEmpty() && !deferTranscriptForInlineTag) {
                        runCatching { org.koin.core.context.GlobalContext.get().get<okhttp3.OkHttpClient>() }.getOrNull()?.let { httpClient ->
                            audioUrls.forEach { audioUrl ->
                                AudioTranscriptCache.enqueue(
                                    context = context,
                                    uriString = audioUrl,
                                    settings = settings,
                                    assistant = assistant,
                                    providers = providerManager,
                                    httpClient = httpClient,
                                    appScope = appScope,
                                )
                            }
                        }
                    }


                    // 开始补全
                    if (answer) {
                        try {
                            timing?.mark("auto_compression_started")
                            autoCompressConversationIfNeeded(
                                conversationId = conversationId,
                                conversation = getConversationFlow(conversationId).value
                            )
                            timing?.mark("auto_compression_finished")
                            val voiceCallRuntimeState = if (notifyEndedEvent) {
                                VoiceCallRuntimeState.ENDED
                            } else {
                                requestMode.defaultVoiceCallRuntimeState()
                            }
                            val voiceCallUserEventState = when {
                                notifyEndedEvent -> VoiceCallRuntimeState.ENDED
                                includeVoiceCallConnectedEvent && requestMode == ChatRequestMode.VoiceCall ->
                                    VoiceCallRuntimeState.ACTIVE

                                else -> null
                            }
                            val requestParts = if (requestMode == ChatRequestMode.VoiceCall) {
                                requestMessagePartsProvider?.invoke().orEmpty()
                            } else emptyList()
                            handleMessageComplete(
                                conversationId = conversationId,
                                requestMode = requestMode,
                                voiceCallRuntimeState = voiceCallRuntimeState,
                                voiceCallUserEventState = voiceCallUserEventState,
                                requestTiming = timing,
                                call = call,
                                requestMessageParts = requestParts,
                                onVoiceCallVisualSendStatus = onVoiceCallVisualSendStatus,
                            )
                        } finally {
                            if (deferTranscriptForInlineTag && audioUrls.isNotEmpty()) {
                                audioUrls.forEach(AudioTranscriptCache::clearWaitingForAi)
                            }
                        }
                    }

                    _generationDoneFlow.emit(
                        GenerationDoneEvent(
                            conversationId = conversationId,
                            requestMode = requestMode,
                        )
                    )
                } catch (e: Exception) {
                    if (requestMessagePartsProvider != null) {
                        onVoiceCallVisualSendStatus?.invoke(
                            if (e is CancellationException) VoiceCallVisualSendStatus.CANCELLED
                            else VoiceCallVisualSendStatus.FAILED,
                        )
                    }
                    if (e is CancellationException) throw e
                    timing?.mark("send_failed")
                    if (pending != null && session.pendingUserNode.value === pending) {
                        compressionDiagnostics.recordFailure("persistence", e)
                    }
                    Logging.log(TAG, "sendMessage failed: ${e.safeFailureDiagnostic()}")
                    addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
                }
            }
            if (pending != null) {
                session.pendingUserNode.value = pending
                job.invokeOnCompletion {
                    if (session.pendingUserNode.compareAndSet(pending, null) && !session.deleted) {
                        onInputRejected?.invoke()
                    }
                }
            }
            session.setJob(job)
        }
        if (answer) startBackgroundGenerationIfNeeded()
    }

    private fun preprocessUserInputParts(parts: List<UIMessagePart>, assistant: Assistant): List<UIMessagePart> {
        return parts.map { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    part.copy(
                        text = part.text.replaceRegexes(
                            assistant = assistant,
                            scope = AssistantAffectScope.USER,
                            visual = false
                        )
                    )
                }

                else -> part
            }
        }
    }

    // ---- 重新生成消息 ----

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true
    ) {
        // Ordinary regeneration cannot recreate the transient observations of a polling round.
        if (regenerateAssistantMsg && message.mcpTaskReplySource() != null) return
        val session = acquireSession(conversationId)
        session.releaseAfter {
            val snapshot = session.state.value
            if (snapshot.messageNodes.none { it.id !in snapshot.compressedMessageNodeIds && it.currentMessage.id == message.id }) return
            val closingRecord = callFinalizations.pendingRecord(conversationId)
            val previousJob = session.getJob()
            previousJob?.cancel()

            val job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    previousJob?.join()
                    closingRecord?.join()
                    // The job is registered before start. New work waits for any ongoing cleanup.
                    storageMaintenance.withLock { }
                    val conversation = session.state.value

                    if (message.role == MessageRole.USER) {
                        // 如果是用户消息，则截止到当前消息
                        mutateConversation(conversationId) { latest ->
                            latest.truncateAtUser(message.id)
                        }
                        autoCompressConversationIfNeeded(conversationId, getConversationFlow(conversationId).value, message)
                        handleMessageComplete(conversationId, taskCutoff = message)
                    } else {
                        if (regenerateAssistantMsg) {
                            val node = conversation.getMessageNodeByMessage(message)
                            val nodeIndex = conversation.messageNodes.indexOf(node)
                            require(nodeIndex >= 0 && conversation.messageNodes[nodeIndex].id !in conversation.compressedMessageNodeIds) { "Message not found" }
                            val isTailRegenerate = shouldAutoCompressBeforeRegeneration(conversation, message)
                            if (isTailRegenerate) autoCompressConversationIfNeeded(conversationId, conversation, message)
                            val latestNodeIndex = getConversationFlow(conversationId).value.messageNodes.indexOfFirst { it.id == node?.id }
                            require(latestNodeIndex >= 0) { "Message not found after compression" }
                            handleMessageComplete(
                                conversationId, messageRange = 0..<latestNodeIndex,
                                allowMidTurnAutoCompression = isTailRegenerate,
                                taskCutoff = message,
                            )
                        } else {
                            persistConversation(conversationId)
                        }
                    }

                    _generationDoneFlow.emit(
                        GenerationDoneEvent(
                            conversationId = conversationId,
                            requestMode = ChatRequestMode.Normal,
                        )
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
                }
            }

            session.setJob(job)
        }
        if (message.role == MessageRole.USER || regenerateAssistantMsg) {
            startBackgroundGenerationIfNeeded()
        }
    }

    // ---- 处理工具调用审批 ----

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
    ) {
        val invite = VoiceCallInviteDeadlines.forTool(context, toolCallId)
        if (invite?.heartbeatCaller != null || invite?.status?.let { it != "pending" } == true ||
            VoiceCallInviteDeadlines.ownsHeartbeatAnswer(toolCallId)
        ) return
        resumeToolApproval(conversationId, toolCallId, approved, reason, answer)
    }

    internal fun acceptForegroundChatVoiceCall(conversationId: Uuid, toolCallId: String, call: VoiceCallSpeechSource): Boolean {
        if (VoiceCallSessionRegistry.isActive()) return false
        val tool = getOrCreateSession(conversationId).state.value.currentMessages
            .lastOrNull()?.getTools()?.firstOrNull {
                it.toolCallId == toolCallId && it.toolName == REQUEST_VOICE_CALL_TOOL_NAME &&
                    it.isPending && !it.isHeartbeatVoiceCall()
            } ?: return false
        if (!VoiceCallInviteDeadlines.recordForegroundChatAnswer(context, tool.toolCallId)) return false
        resumeToolApproval(conversationId, tool.toolCallId, approved = true, acceptedInvitation = true, call = call)
        return true
    }

    internal fun acceptHeartbeatVoiceCall(conversationId: Uuid, invitationId: String, call: VoiceCallSpeechSource): Boolean {
        if (!VoiceCallInviteDeadlines.ownsHeartbeatAnswer(invitationId)) return false
        val invite = VoiceCallInviteDeadlines.forTool(context, invitationId) ?: return false
        val session = getOrCreateSession(conversationId)
        if (VoiceCallSessionRegistry.isActive() || (invite.heartbeatCaller != null && session.isGenerating)) return false
        val conversation = session.state.value
        val tool = conversation.currentMessages.lastOrNull()?.getTools()?.firstOrNull {
            it.toolCallId == invitationId && it.toolName == REQUEST_VOICE_CALL_TOOL_NAME &&
                it.isPending && it.isHeartbeatVoiceCall() == (invite.heartbeatCaller != null)
        } ?: return false
        if (invite.conversationId != conversationId.toString() ||
            invite.caller?.assistantId != conversation.assistantId.toString()
        ) return false
        VoiceCallInviteDeadlines.finishHeartbeatAnswer(context, invitationId, accepted = true) ?: return false
        resumeToolApproval(conversationId, tool.toolCallId, approved = true, acceptedInvitation = true, call = call)
        return true
    }

    internal fun abandonHeartbeatVoiceCallAnswer(invitationId: String) {
        val resolved = VoiceCallInviteDeadlines.finishHeartbeatAnswer(context, invitationId, accepted = false) ?: return
        recordIncomingVoiceCallOutcome(resolved)
    }

    internal fun declineIncomingVoiceCall(invitationId: String): Job? {
        val resolved = VoiceCallInviteDeadlines.resolveHeartbeat(context, invitationId, "declined")
            ?: VoiceCallInviteDeadlines.dismissChat(context, invitationId)
            ?: return null
        return recordIncomingVoiceCallOutcome(resolved)
    }

    internal fun declineHeartbeatVoiceCall(invitationId: String): Job? = declineIncomingVoiceCall(invitationId)

    internal fun recordIncomingVoiceCallOutcome(invitation: VoiceCallInviteDeadline): Job? {
        if (invitation.heartbeatCaller != null) return recordHeartbeatVoiceCallOutcome(invitation)
        val reason = when (invitation.status) {
            "missed" -> VOICE_CALL_TIMEOUT_REASON
            "declined" -> "User declined the voice call."
            else -> VOICE_CALL_UNAVAILABLE_MESSAGE
        }
        return resolveChatVoiceCall(invitation, reason)
    }

    private val chatVoiceCallReceiptsInProgress = mutableSetOf<String>()

    private fun resolveChatVoiceCall(invitation: VoiceCallInviteDeadline, reason: String): Job? {
        val conversationId = Uuid.parseOrNull(invitation.conversationId) ?: return null
        val toolId = invitation.toolCallId ?: return null
        synchronized(chatVoiceCallReceiptsInProgress) {
            if (!chatVoiceCallReceiptsInProgress.add(invitation.id)) return null
        }
        return appScope.launch(Dispatchers.IO) {
            initializeConversation(conversationId)
            fun isPending(): Boolean = getConversationFlow(conversationId).value.currentMessages
                .lastOrNull()?.getTools()?.any {
                    it.toolCallId == toolId && it.toolName == REQUEST_VOICE_CALL_TOOL_NAME && it.isPending
                } == true
            if (isPending()) resumeToolApproval(conversationId, toolId, approved = false, reason = reason).join()
            if (!isPending()) VoiceCallInviteDeadlines.acknowledgeReceipt(context, invitation.id)
        }.also { job ->
            job.invokeOnCompletion {
                synchronized(chatVoiceCallReceiptsInProgress) { chatVoiceCallReceiptsInProgress.remove(invitation.id) }
            }
        }
    }

    internal fun recordHeartbeatVoiceCallOutcome(invitation: VoiceCallInviteDeadline): Job? {
        val conversationId = Uuid.parseOrNull(invitation.conversationId) ?: return null
        val toolId = invitation.toolCallId ?: return null
        return closeHeartbeatVoiceCallTool(conversationId, toolId, invitation.status, receiptId = invitation.id)
    }

    internal fun closeHeartbeatVoiceCallTool(
        conversationId: Uuid, toolId: String, status: String, receiptId: String? = null,
    ): Job =
        appScope.launch(Dispatchers.IO) {
            val reason = when (status) {
                "missed" -> "The voice call was not answered within 60 seconds."
                "declined" -> "The user declined the voice call."
                else -> "The voice call invitation could not be delivered."
            }
            updateStoredConversation(conversationId) { conversation ->
                conversation.copy(messageNodes = conversation.messageNodes.map { node ->
                    node.copy(messages = node.messages.map { message ->
                        message.copy(parts = message.parts.map { part ->
                            if (part is UIMessagePart.Tool && part.toolCallId == toolId && part.isPending && part.isHeartbeatVoiceCall()) {
                                part.copy(
                                    approvalState = ToolApprovalState.Denied(reason),
                                    output = listOf(UIMessagePart.Text(buildJsonObject {
                                        put("success", false)
                                        put("status", status)
                                        put("message", reason)
                                    }.toString())),
                                )
                            } else part
                        })
                    })
                })
            }
            if (receiptId != null) VoiceCallInviteDeadlines.acknowledgeReceipt(context, receiptId)
        }

    private fun resumeToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        acceptedInvitation: Boolean = false,
        call: VoiceCallSpeechSource? = null,
    ): Job {
        return acquireSession(conversationId).let { session ->
            session.releaseAfter {
                val invite = VoiceCallInviteDeadlines.forTool(context, toolCallId)
                val inviteStatus = invite?.effectiveStatus(System.currentTimeMillis())
                val effectiveApproved = approved && (acceptedInvitation || inviteStatus == null || inviteStatus == "pending")
                val effectiveReason = if (approved && !effectiveApproved) {
                    if (inviteStatus == "missed") VOICE_CALL_TIMEOUT_REASON else "The voice call invitation is no longer active."
                } else reason
                VoiceCallInviteDeadlines.complete(context, toolCallId, effectiveApproved, effectiveReason)
                val closingRecord = callFinalizations.pendingRecord(conversationId)
                val previousJob = session.getJob()
                previousJob?.cancel()

                val job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    try {
                        previousJob?.join()
                        closingRecord?.join()
                        // The job is registered before start. New work waits for any ongoing cleanup.
                        storageMaintenance.withLock { }
                        val conversation = session.state.value
                        val isVoiceCallTool = conversation.messageNodes.any { node ->
                            node.messages.any { message ->
                                message.parts.any { part ->
                                    part is UIMessagePart.Tool &&
                                        part.toolCallId == toolCallId &&
                                        part.toolName == REQUEST_VOICE_CALL_TOOL_NAME
                                }
                            }
                        }
                        val acceptedVoiceCall = effectiveApproved && answer == null && isVoiceCallTool
                        val resumeRequestMode = if (acceptedVoiceCall) {
                            ChatRequestMode.VoiceCall
                        } else {
                            ChatRequestMode.Normal
                        }
                        val newApprovalState = when {
                            answer != null -> ToolApprovalState.Answered(answer)
                            effectiveApproved -> ToolApprovalState.Approved
                            else -> ToolApprovalState.Denied(effectiveReason)
                        }
                        val connectedVoiceCallOutput = if (acceptedVoiceCall) {
                            listOf(
                                UIMessagePart.Text(
                                    buildJsonObject {
                                        put("success", true)
                                        put("status", "connected")
                                        put(
                                            "message",
                                            VOICE_CALL_ACTIVE_TOOL_STATUS,
                                        )
                                    }.toString()
                                )
                            )
                        } else {
                            null
                        }

                        // Update the tool approval state
                        val updatedConversation = mutateConversation(conversationId) { latest ->
                            val updatedNodes = latest.messageNodes.map { node ->
                                node.copy(
                                    messages = node.messages.map { msg ->
                                        msg.copy(
                                            parts = msg.parts.map { part ->
                                                when {
                                                    part is UIMessagePart.Tool && part.toolCallId == toolCallId && part.isPending -> {
                                                        part.copy(
                                                            approvalState = newApprovalState,
                                                            output = connectedVoiceCallOutput ?: part.output,
                                                        )
                                                    }

                                                    else -> part
                                                }
                                            }
                                        )
                                    }
                                )
                            }
                            latest.copy(messageNodes = updatedNodes)
                        }
                        val updatedNodes = updatedConversation.messageNodes

                        // Check if there are still pending tools
                        val hasPendingTools = updatedNodes.any { node ->
                            node.currentMessage.parts.any { part ->
                                part is UIMessagePart.Tool && part.isPending
                            }
                        }

                        // Only continue generation when all pending tools are handled
                        if (!hasPendingTools) {
                            handleMessageComplete(
                                conversationId = conversationId,
                                requestMode = resumeRequestMode,
                                call = call,
                            )
                        }

                        _generationDoneFlow.emit(
                            GenerationDoneEvent(
                                conversationId = conversationId,
                                requestMode = resumeRequestMode,
                            )
                        )
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        addError(e, conversationId, title = context.getString(R.string.error_title_tool_approval))
                    }
                }

                session.setJob(job)
                startBackgroundGenerationIfNeeded()
                job
            }
        }
    }

    internal fun reportVoiceCallClosed(conversationId: Uuid, close: VoiceCallFinalization) {
        val session = getOrCreateSession(conversationId)
        val generation = session.getJob()
        val started = System.nanoTime()
        callFinalizations.start(conversationId, generation) { recordSaved ->
            val activeSession = acquireSession(conversationId)
            activeSession.releaseAfter {
                try {
                    storageMaintenance.withLock { }
                    if (activeSession.deleted) return@releaseAfter
                    val initialAudio = withContext(Dispatchers.Main) { close.audioSnapshot() }
                    val saved = mutateConversation(conversationId) { latest ->
                        latest.finishVoiceCall(close, initialAudio, ::cancelToolByUser)
                    }
                    recordSaved()
                    val record = saved.standaloneVoiceCallRecord(close.call.callId) ?: return@releaseAfter
                    val audio = withContext(Dispatchers.Main) {
                        close.awaitAudioSaves()
                        close.audioSnapshot().filterKeys { it in record.messageIds }
                    }
                    if (audio != record.audioSegmentsByMessageId && !activeSession.deleted) {
                        conversationPersistence.updateStoredConversation(conversationId) { latest ->
                            latest.withFinalVoiceCallAudio(record.callId, audio)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    addError(e, conversationId, title = context.getString(R.string.error_title_voice_call))
                } finally {
                    recordHangupDuration(DiagnosticField.HANGUP_BACKGROUND_PERSIST_MS, started)
                }
            }
        }
    }

    // ---- 处理消息补全 ----

    private suspend fun handleMessageComplete(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>? = null,
        requestMode: ChatRequestMode = ChatRequestMode.Normal,
        voiceCallRuntimeState: VoiceCallRuntimeState = requestMode.defaultVoiceCallRuntimeState(),
        voiceCallUserEventState: VoiceCallRuntimeState? = null,
        additionalSystemPrompt: String? = null,
        allowVoiceCallAudioTags: Boolean = true,
        requestTiming: GenerationTimingTrace? = null,
        requestMessageParts: List<UIMessagePart> = emptyList(),
        onVoiceCallVisualSendStatus: ((VoiceCallVisualSendStatus) -> Unit)? = null,
        call: VoiceCallSpeechSource? = null,
        taskCutoff: UIMessage? = null,
        allowMidTurnAutoCompression: Boolean = requestMode == ChatRequestMode.Normal && messageRange == null,
    ) {
        val timing = requestTiming ?: if (requestMode == ChatRequestMode.VoiceCall) {
            GenerationTimingTrace("voice_call:$conversationId")
        } else null
        val turnTiming = timing.takeIf { BuildConfig.DEBUG }
        timing?.mark("completion_handler_started")
        val settings = settingsStore.settingsFlow.first()
        val initialConversation = getConversationFlow(conversationId).value
        val configuredAssistant = settings.getAssistantById(initialConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val assistant = configuredAssistant.withConversationTimeMode(
            initialConversation.withEffectiveTime(configuredAssistant).compressionTimeMode,
        )
        val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId) ?: run {
            onVoiceCallVisualSendStatus?.invoke(VoiceCallVisualSendStatus.FAILED)
            return
        }
        val requestModel = model.withSearchToolsEnabled(
            enabled = settings.enableWebSearch && assistant.webSearchEnabled,
        )

        val senderName = if (assistant.useAssistantAvatar) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }

        val generationJob = currentCoroutineContext().job
        var speechReply: VoiceCallSpeechSource.Reply? = null
        var visualResponseReported = false
        var initialAssistantParts: List<UIMessagePart>? = null
        var initialAssistantId: Uuid? = null
        var replyId: Uuid? = null
        runCatching {
            val requestContainsImages = requestMessageParts.any { it is UIMessagePart.Image }
            if (requestMessageParts.isNotEmpty()) {
                require(requestMode == ChatRequestMode.VoiceCall) { "画面只能随当前通话发言发送" }
            }
            if (requestContainsImages) {
                require(model.supportsVoiceCallImages()) {
                    "当前聊天模型未启用图片输入，请选择支持图片的模型后再开启视频或屏幕共享。"
                }
            }

            // reset suggestions
            updateConversationState(conversationId) { it.copy(chatSuggestions = emptyList()) }


            // check invalid messages
            checkInvalidMessages(conversationId)
            val conversation = getConversationFlow(conversationId).value
            val voiceCallRuntimePrompt = buildVoiceCallRuntimeRequestPrompt(
                state = voiceCallRuntimeState,
                includeConnectionEvent = voiceCallUserEventState != null,
            )
            val voiceCallProvider = settings.getSelectedTTSProvider().takeIf {
                allowVoiceCallAudioTags && requestMode == ChatRequestMode.VoiceCall
            }
            val voiceCallAudioTagMode = VoiceCallAudioTagMode.DISABLED.forVoiceCallProvider(voiceCallProvider)

            // start generating
            val session = getOrCreateSession(conversationId)
            // Both modes upload the same history projection; audio directions belong to speech, not cached history.
            val generationMessages = conversation.messagesForGeneration(messageRange)
                .map(UIMessage::withoutVoiceCallAudioTagsForNormalContext)
            val currentMessages = conversation.currentMessages
            currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }?.let {
                initialAssistantId = it.id
                initialAssistantParts = it.parts
            }
            val generationBaseMessageIds = currentMessages.mapTo(mutableSetOf()) { it.id }
            val selectedUserId = if (messageRange != null) {
                generationMessages.lastOrNull { it.role == MessageRole.USER }?.id
            } else {
                null
            }
            val diagnosticTurn = currentMessages.asSequence()
                .takeWhile { it.id != selectedUserId }
                .count { it.role == MessageRole.USER } + if (selectedUserId == null) 0 else 1
            if (requestMode == ChatRequestMode.VoiceCall) {
                speechReply = call?.begin(
                    generationJob = currentCoroutineContext().job,
                    historyMessageIds = generationBaseMessageIds,
                    tagMode = voiceCallAudioTagMode,
                    timing = turnTiming,
                )
            }
            val momentScopeId = conversation.momentScopeId(assistant)
            val anonymousQuestionScopeId = conversation.personaScopeId(assistant)
            val anonymousQuestionContextPrompt = when {
                requestMode == ChatRequestMode.Normal && assistant.anonymousQuestionBoxEnabled ->
                    buildAnonymousQuestionContextPromptIfNeeded(anonymousQuestionScopeId, generationMessages)
                else -> null
            }
            val momentContextPrompt = when {
                requestMode == ChatRequestMode.Normal && assistant.momentsEnabled -> buildMomentContextPromptIfNeeded(
                    assistantId = momentScopeId,
                    messages = generationMessages,
                )

                else -> null
            }
            val runtimeProtocolPrompt = listOfNotNull(
                voiceCallRuntimePrompt,
                if (requestMode == ChatRequestMode.VoiceCall) listOfNotNull(
                    VOICE_CALL_SYSTEM_PROMPT_COMMON.trimIndent(),
                    buildVoiceCallAudioTagPrompt(voiceCallProvider.effectiveVoiceWorldbook()),
                    requestMode.voicePaceProtocol(voiceCallRuntimeState),
                ).joinToString("\n\n") else null,
                if (requestMode == ChatRequestMode.Normal &&
                    LocalToolOption.InteractiveWidget in assistant.localTools
                ) INTERACTIVE_WIDGET_PROTOCOL.trimIndent() else null,
            ).joinToString("\n\n").takeIf { it.isNotBlank() }
            val runtimeUserContextPrompt = listOfNotNull(
                momentContextPrompt,
                anonymousQuestionContextPrompt,
            ).joinToString("\n\n").takeIf { it.isNotBlank() }
            val callSummaryPrompt = conversation.voiceCallSummaryPrompt(messageRange)
            val requestSummary = conversation.summaryForRequest(messageRange)
            var voiceCallFailureReported = false
            Log.i("PromptCacheContext", "conversation=$conversationId requestMode=$requestMode runtimeState=$voiceCallRuntimeState " +
                "connectionEvent=${voiceCallUserEventState != null} historyProjection=spoken_text")
            val streamProjection = ConversationStreamProjection()
            val midTurnCompression = if (allowMidTurnAutoCompression && requestMode == ChatRequestMode.Normal) {
                MidTurnAutoCompression(
                    context = context,
                    settings = settings,
                    assistant = assistant,
                    initialMessages = generationMessages,
                    publish = { messages ->
                        if (session.getJob() !== generationJob || !generationJob.isActive) {
                            throw CancellationException("Generation replaced")
                        }
                        session.updateGenerationState(generationJob) { current ->
                            streamProjection.publish(current, messages, System.nanoTime(), force = true)
                        }
                    },
                    currentConversation = { getConversationFlow(conversationId).value },
                    persist = { persistConversation(conversationId) },
                    compress = { plan, _, protectedCount ->
                        session.processingStatus.value = context.getString(R.string.chat_page_compressing)
                        try {
                            runCompression(
                                conversationId,
                                source = CompressionSource.MID_TURN_AUTO,
                                plan = plan,
                                keepRecentMessages = plan.keepRecentMessages,
                                compressVisibleNodes = plan.compressVisibleNodes,
                                protectedTrailingNodeCount = protectedCount,
                                taskCutoff = taskCutoff,
                            )
                        } finally {
                            session.processingStatus.value = null
                        }
                    },
                    taskCutoff = taskCutoff,
                    onFailure = { Logging.log(TAG, "midTurnCompression: ${it.safeFailureDiagnostic()}") },
                )
            } else null
            var voiceDiagnostics: GenerationResponseDiagnostics? = null
            var saveVoiceReplyTranscript: ((String) -> Unit)? = null
            var pendingQuoteMessages: List<UIMessage>? = null
            var imageReferenceStepMessages = emptyList<UIMessage>()
            val imageRecall = generationMessages.lastOrNull { it.role == MessageRole.USER }
                ?.takeIf { requestMode == ChatRequestMode.Normal }?.let { user ->
                    ChatImageRecall(
                        requestId = user.id,
                        selected = user.quote?.takeIf { it.image != null },
                        filesDir = filesManager.appFilesDir,
                        vision = requestModel.supportsImageInput(),
                        quoteEnabled = assistant.enableAiMessageQuote,
                        readCurrent = {
                            val live = session.state.value
                            val selected = user.quote?.takeIf { it.image != null }
                            val source = if (selected != null) live.withSelectedImage(selected) else live
                            source.takeIf {
                                !session.deleted && session.getJob() === generationJob && generationJob.isActive &&
                                    it.id == conversationId && it.assistantId == conversation.assistantId &&
                                    live.compressedMessageNodeIds == session.state.value.compressedMessageNodeIds
                            }
                        },
                        cachedOcr = { HistoricalImageOcr.cachedTranscript(context, it.url) },
                    )
                }
            val generationFlow = generationHandler.generateText(
                imageRecall = imageRecall,
                quoteConversation = conversation.takeUnless { requestMode == ChatRequestMode.VoiceCall },
                onPendingQuote = { pendingQuoteMessages = it },
                onAfterToolsStep = midTurnCompression?.let { it::afterToolsStep },
                onBeforeToolsStep = { imageReferenceStepMessages = it },
                requestMessageParts = requestMessageParts,
                requestMessagePartsEnabled = {
                    if (requestMode != ChatRequestMode.VoiceCall || requestMessageParts.isEmpty()) {
                        true
                    } else {
                        val latestSettings = settingsStore.settingsFlow.first()
                        val latestAssistant = latestSettings.getAssistantById(assistant.id)
                        latestAssistant?.voiceCallVisualEnabled == true &&
                            (!requestContainsImages || latestSettings.findModelById(
                                latestAssistant.chatModelId ?: latestSettings.chatModelId
                            )?.supportsVoiceCallImages() == true)
                    }
                },
                suppressContentLogs = requestMode == ChatRequestMode.VoiceCall || requestMessageParts.isNotEmpty(),
                onInputWarning = { warning ->
                    val title = if (requestMode == ChatRequestMode.VoiceCall) {
                        context.getString(R.string.error_title_voice_call)
                    } else "图片识别"
                    addError(warning, conversationId, title = title)
                },
                settings = settings,
                model = requestModel,
                processingStatus = session.processingStatus,
                messages = generationMessages,
                startNewAssistantMessage = requestMode == ChatRequestMode.VoiceCall ||
                    conversation.regenerationFollowsPollingReply(messageRange, generationMessages.lastOrNull()),
                assistant = if (requestMode == ChatRequestMode.VoiceCall &&
                    ((settings.getSelectedTTSProvider() as? TTSProviderSetting.ElevenLabs)?.let {
                        it.fullDuplex && it.isElevenLabsV4Family()
                    } == true || settings.getSelectedTTSProvider() is TTSProviderSetting.FishAudio)
                ) assistant.copy(streamOutput = true) else assistant,
                conversationId = conversation.id,
                requestSource = requestMode.name,
                diagnosticTurn = diagnosticTurn,
                onVoiceToolStep = { diagnostics, saveTranscript ->
                    voiceDiagnostics = diagnostics
                    saveVoiceReplyTranscript = saveTranscript
                },
                voiceCallTiming = turnTiming,
                conversationSystemPrompt = conversation.customSystemPrompt,
                conversationContextSummary = requestSummary,
                conversationUsageContextVersion = compressionUsageContextVersion(
                    requestSummary, conversation.compressionContextNodeIds,
                ),
                conversationModeInjectionIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                runtimeStateSystemPrompt = additionalSystemPrompt,
                voiceCallSummaryPrompt = callSummaryPrompt,
                mcpTaskSummaryPrompt = conversation.mcpTaskSummaryPrompt(messageRange, taskCutoff = taskCutoff),
                runtimeProtocolPrompt = runtimeProtocolPrompt,
                runtimeUserContextPrompt = runtimeUserContextPrompt,
                runtimeOptions = ToolRuntimeOptions(
                    scope = if (requestMode == ChatRequestMode.VoiceCall) ExecutionScope.VOICE_CALL else ExecutionScope.NORMAL,
                    voiceEnded = voiceCallRuntimeState == VoiceCallRuntimeState.ENDED,
                ),
                extraSystemPrompt = conversationToolPrompt(assistant),
                memories = buildList {
                    // 本地记忆工具记录统一属于助手，所有会话都读取同一份记忆。
                    addAll(memoryRepository.getMemories(MemoryScope.assistant(assistant.id)))
                },
                inputTransformers = buildList {
                    add(HeartbeatVoiceCallContextTransformer)
                    addAll(chatInputTransformers)
                    add(templateTransformer)
                    add(MessageQuoteInputTransformer(requestMode != ChatRequestMode.VoiceCall) { outgoing ->
                        val latest = session.state.value
                        val requestId = generationMessages.lastOrNull { it.role == MessageRole.USER }?.id
                        latest.scopeArchivedQuotes(outgoing, requestId) { nodeId ->
                            conversationRepo.getHistoryNodes(conversationId, listOf(nodeId)).singleOrNull()
                        }
                    })
                },
                outputTransformers = outputTransformers,
                tools = chatToolFactory.createConversationTools(
                    imageRecall = imageRecall,
                    settings = settings,
                    assistant = assistant,
                    model = requestModel,
                    legacyToolNames = generationMessages.lastOrNull()?.getTools()
                        ?.filterNot { it.isExecuted }?.mapTo(mutableSetOf()) { it.toolName }.orEmpty(),
                    conversation = conversation,
                    voiceCallActive = requestMode == ChatRequestMode.VoiceCall,
                    readChatMessages = {
                        val live = session.state.value
                        if (session.deleted || session.getJob() !== generationJob || !generationJob.isActive ||
                            live.assistantId != conversation.assistantId
                        ) emptyList() else chatImageReferenceMessages(live, generationMessages, imageReferenceStepMessages)
                    },
                ),
            )
            var latestPrimaryMessages: List<UIMessage>? = null

            coroutineScope {
                generationFlow.onStart {
                    onVoiceCallVisualSendStatus?.invoke(
                        VoiceCallVisualSendStatus.GENERATION_FLOW_COLLECTION_STARTED,
                    )
                }.onCompletion {
                    if (session.getJob() !== generationJob) return@onCompletion
                    timing?.mark("generation_flow_completed")
                    // 取消 Live Update 通知
                    cancelLiveUpdateNotification(conversationId)

                    // 可能被取消了，或者意外结束，兜底更新
                    session.updateGenerationState(generationJob, allowCancelled = true) { currentConversation ->
                        if (session.getJob() !== generationJob) return@updateGenerationState currentConversation
                        val conversationBeforeFinish = streamProjection.publish(
                            conversation = currentConversation,
                            messages = pendingQuoteMessages ?: latestPrimaryMessages.orEmpty(),
                            nowNanos = System.nanoTime(),
                            force = true,
                        )
                        val updatedConversation = conversationBeforeFinish.copy(
                            messageNodes = conversationBeforeFinish.messageNodes.map { node ->
                                node.copy(messages = node.messages.map { it.finishReasoning() })
                            },
                            updateAt = Instant.now()
                        )
                        updatedConversation
                    }
                    timing?.mark("final_state_published")

                    if (it == null && generationJob.isActive && !isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration) {
                        sendGenerationDoneNotification(conversationId, senderName)
                    }
                }.collect { chunk ->
                    currentCoroutineContext().ensureActive()
                    if (session.getJob() !== generationJob) throw CancellationException("Generation replaced")
                    if (!visualResponseReported) {
                        visualResponseReported = true
                        onVoiceCallVisualSendStatus?.invoke(VoiceCallVisualSendStatus.RESPONSE_RECEIVED)
                    }
                    when (chunk) {
                        is GenerationChunk.Messages -> {
                            val chunkMessages = chunk.messages
                            timing?.firstText("generation_text_received", chunkMessages.lastOrNull())
                            latestPrimaryMessages = chunkMessages
                            speechReply?.publish(chunkMessages)
                            streamProjection.publishStreaming(this, session, generationJob, chunkMessages) { published ->
                                timing?.firstText("text_state_published", published)
                            }

                            if (!voiceCallFailureReported && requestMode == ChatRequestMode.Normal && chunkMessages.any { message ->
                                    message.parts.any { part ->
                                        part is UIMessagePart.Tool &&
                                            part.toolName == REQUEST_VOICE_CALL_TOOL_NAME &&
                                            part.output.any { output ->
                                                output is UIMessagePart.Text &&
                                                    output.text.contains(VOICE_CALL_UNAVAILABLE_MESSAGE)
                                            }
                                    }
                                }) {
                                voiceCallFailureReported = true
                                addError(
                                    IllegalStateException(VOICE_CALL_UNAVAILABLE_MESSAGE),
                                    conversationId,
                                    title = context.getString(R.string.error_title_voice_call),
                                )
                            }

                            // 如果应用不在前台，发送 Live Update 通知
                            if (!isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration && settings.displaySetting.enableLiveUpdateNotification) {
                                sendLiveUpdateNotification(conversationId, chunkMessages, senderName)
                            }
                        }
                    }
                }
            }

            if (requestMode == ChatRequestMode.Normal) {

                try {
                    val materializationBase = getConversationFlow(conversationId).value
                    chatVoiceReplyMaterializer.materialize(
                        conversation = materializationBase,
                        diagnostics = voiceDiagnostics,
                        onTranscript = saveVoiceReplyTranscript,
                        generationBaseMessageIds = generationBaseMessageIds,
                        settings = settings,
                        onUpdate = { result ->
                            if (generationJob.isActive && session.getJob() === generationJob) {
                                val originalMessages = materializationBase.messageNodes.flatMap { it.messages }.associateBy { it.id }
                                val changedMessages = result.messageNodes.flatMap { it.messages }
                                    .filter { originalMessages[it.id] != it }.associateBy { it.id }
                                session.updateGenerationState(generationJob) { latest ->
                                    latest.copy(messageNodes = latest.messageNodes.map { node ->
                                        node.copy(messages = node.messages.map { message ->
                                            changedMessages[message.id]?.let { changed ->
                                                message.copy(parts = changed.parts, annotations = changed.annotations)
                                            } ?: message
                                        })
                                    })
                                }
                            }
                        },
                    )
                } catch (error: Throwable) {
                    if (error !is CancellationException) {
                        compressionDiagnostics.recordFailure("voice_materialization", error)
                    }
                    throw error
                }

                if (assistant.enableStickers) {
                    session.bindNewStickers(
                        generationJob, settingsStore, generationBaseMessageIds, generationMessages.lastOrNull(),
                        latestPrimaryMessages.orEmpty(), assistant.id, providerManager, appScope, context.filesDir, context.cacheDir,
                    )
                }
                if (latestPrimaryMessages != null) {
                    replyId = session.state.value.currentMessages.lastOrNull {
                        (it.id !in generationBaseMessageIds || it.id == initialAssistantId) &&
                            it.isNewChatReply(initialAssistantId, initialAssistantParts)
                    }?.id
                }
            }
        }.onFailure {
            onVoiceCallVisualSendStatus?.invoke(
                if (it is CancellationException) VoiceCallVisualSendStatus.CANCELLED
                else VoiceCallVisualSendStatus.FAILED,
            )
            speechReply?.finish(cancelled = true)
            // 取消 Live Update 通知
            cancelLiveUpdateNotification(conversationId)

            withContext(NonCancellable) {
                runCatching { conversationPersistence.persistGeneration(conversationId, generationJob) }
                    .onFailure { persistError ->
                        if (persistError is CancellationException && it !is CancellationException) throw persistError
                        Logging.log(TAG, "handleMessageComplete: generation persistence also failed type=${persistError::class.simpleName}")
                    }
            }

            if (it is CancellationException) {
                throw it
            }

            val contextLimit = requestMode == ChatRequestMode.Normal && it.isCompressionContextLimit()
            addError(
                it, conversationId,
                title = if (it.audioInputExplanation() != null) "语音输入" else context.getString(R.string.error_title_generation),
                solution = ChatErrorSolution.CompressContext.takeIf { contextLimit },
                suggestedContextTokens = if (contextLimit) it.extractReportedContextLimitTokens() else null,
            )
            Logging.log(TAG, "handleMessageComplete failed: ${it.safeFailureDiagnostic()}")
        }.onSuccess {
            if (!generationJob.isActive || getOrCreateSession(conversationId).getJob() !== generationJob) {
                speechReply?.finish(cancelled = true)
                onVoiceCallVisualSendStatus?.invoke(VoiceCallVisualSendStatus.CANCELLED)
                generationJob.ensureActive()
                throw CancellationException("Generation replaced")
            }
            onVoiceCallVisualSendStatus?.invoke(VoiceCallVisualSendStatus.COMPLETED)
            val finalConversation = getConversationFlow(conversationId).value
            speechReply?.refreshFinal(finalConversation.currentMessages)
            speechReply?.finish()
            timing?.mark("speech_input_finished")
            timing?.mark("conversation_save_started")
            conversationPersistence.persistConversation(conversationId, generationJob, replyId)
            timing?.mark("conversation_save_finished")
            if (requestMode == ChatRequestMode.Normal && voiceCallRuntimeState == VoiceCallRuntimeState.INACTIVE) {
                finalConversation.currentMessages.lastOrNull()?.getTools()?.firstOrNull {
                    it.toolName == REQUEST_VOICE_CALL_TOOL_NAME && it.isPending &&
                        !it.isExecuted && !it.isHeartbeatVoiceCall() && it.toolCallId.isNotBlank()
                }?.let { tool ->
                    VoiceCallInviteDeadlines.beginChat(
                        context = context,
                        conversationId = conversationId.toString(),
                        toolCallId = tool.toolCallId,
                        caller = HeartbeatVoiceCallCaller(
                            assistant.id.toString(), senderName, tool.voiceCallReason(context),
                        ),
                    )
                }
            }

            finalConversation.currentMessages.lastOrNull()
                ?.takeIf {
                    it.role == MessageRole.ASSISTANT && it.parts.isNotEmpty() &&
                        (it.id != initialAssistantId || it.parts != initialAssistantParts)
                }
                ?.let { assistantMessage ->
                    LocalBuildIntegration.onAssistantMessageSent(
                        context = context,
                        message = assistantMessage,
                        assistantId = finalConversation.assistantId,
                    )
                }

            launchWithConversationReference(conversationId) {
                generateTitle(conversationId, finalConversation)
            }
            launchWithConversationReference(conversationId) {
                generateSuggestion(conversationId, finalConversation)
            }
        }
        timing?.mark("completion_handler_returning")
    }

    // ---- 检查无效消息 ----

    private suspend fun buildMomentContextPromptIfNeeded(
        assistantId: Uuid,
        messages: List<UIMessage>,
    ): String? {
        val latestUserText = messages
            .asReversed()
            .firstOrNull { it.role == MessageRole.USER }
            ?.parts
            ?.asMomentPlainText()
            .orEmpty()
        if (!latestUserText.shouldInjectMomentContext()) {
            return null
        }

        val timeline = momentRepository.getTimeline(assistantId).take(6)
        if (timeline.isEmpty()) {
            return """
                ## Moments context
                The user appears to be asking about Moments, but there are no saved Moments for this assistant yet.
                Say this naturally if relevant. Do not invent Moments content.
            """.trimIndent()
        }

        return buildString {
            appendLine("## Moments context")
            appendLine("The user appears to be referring to Moments / social-feed content.")
            appendLine("Use the saved Moments below as lightweight context for this reply. Do not claim there are other Moments, likes, comments, or images beyond this context.")
            appendLine()
            timeline.forEachIndexed { index, entry ->
                appendMomentEntry(index + 1, entry)
            }
        }.trim()
    }

    private suspend fun buildAnonymousQuestionContextPromptIfNeeded(
        scopeId: Uuid,
        messages: List<UIMessage>,
    ): String? {
        val latestUserText = messages
            .asReversed()
            .firstOrNull { it.role == MessageRole.USER }
            ?.parts
            ?.asMomentPlainText()
            .orEmpty()
        if (!latestUserText.shouldInjectAnonymousQuestionContext()) return null

        val entries = anonymousQuestionRepository.getEntries(scopeId).take(6)
        if (entries.isEmpty()) {
            return """
                ## Anonymous question-box context
                The user is referring to the anonymous question box, but it has no saved questions yet.
                Do not invent anonymous questions or replies.
            """.trimIndent()
        }
        return buildString {
            appendLine("## Anonymous question-box context")
            appendLine("Use the saved anonymous questions below only when relevant. Never infer or reveal who wrote them.")
            appendLine()
            entries.forEachIndexed { index, entry ->
                appendAnonymousQuestionEntry(index + 1, entry)
            }
        }.trim()
    }

    private fun String.shouldInjectAnonymousQuestionContext(): Boolean {
        val text = lowercase(Locale.ROOT)
        val strongSignals = listOf("匿名提问箱", "提问箱", "匿名问题", "匿名提问", "匿名箱", "anonymous question")
        if (strongSignals.any { it in text }) return true
        val references = listOf("那条问题", "这个问题", "刚才的问题", "上面的问题", "你问的问题", "回答问题")
        return references.any { it in text }
    }

    private fun StringBuilder.appendAnonymousQuestionEntry(index: Int, entry: AnonymousQuestionEntry) {
        appendLine("$index. Question: ${entry.question.content.take(500)}")
        entry.replies.takeLast(4).forEach { reply ->
            appendLine("Reply: ${reply.content.take(300)}")
        }
        appendLine()
    }

    private fun String.shouldInjectMomentContext(): Boolean {
        val text = lowercase(Locale.ROOT)
        val strongSignals = listOf(
            "朋友圈",
            "朋友 圈",
            "moments",
            "moment",
            "说说",
            "空间动态",
            "动态圈",
            "朋友圈内容",
        )
        if (strongSignals.any { it in text }) return true

        if ("动态规划" in text) return false
        val socialSubjects = listOf(
            "你发",
            "你刚发",
            "你刚才发",
            "我发",
            "我刚发",
            "我刚才发",
            "那条",
            "这条",
            "上条",
            "上一条",
            "刚才那条",
            "下面",
        )
        val socialActions = listOf(
            "动态",
            "点赞",
            "赞了",
            "评论",
            "留言",
            "回复",
            "红点",
            "封面",
            "背景图",
        )
        return socialSubjects.any { it in text } && socialActions.any { it in text }
    }

    private fun StringBuilder.appendMomentEntry(index: Int, entry: MomentEntry) {
        val moment = entry.moment
        val author = when (moment.author) {
            MomentAuthor.USER -> "USER"
            MomentAuthor.ASSISTANT -> "ASSISTANT"
        }
        appendLine("$index. [$author] ${moment.createdAt.toMomentTimeLabel()}")
        if (moment.content.isNotBlank()) {
            appendLine("Content: ${moment.content.take(500)}")
        }
        if (moment.contextNote.isNotBlank()) {
            appendLine("Hidden context note: ${moment.contextNote.take(300)}")
        }
        if (moment.imageUris.isNotEmpty()) {
            appendLine("Images: ${moment.imageUris.size}")
        }
        if (moment.imageDescription.isNotBlank()) {
            appendLine("Image description: ${moment.imageDescription.take(400)}")
        }
        if (moment.aiLiked) {
            appendLine("Assistant liked this user Moment.")
        }
        if (moment.aiReplyContent.isNotBlank()) {
            appendLine("Assistant reaction: ${moment.aiReplyContent.take(300)}")
        }
        if (moment.userLiked) {
            appendLine("User liked this assistant Moment.")
        }
        entry.comments.takeLast(4).forEach { comment ->
            val commentAuthor = when (comment.author) {
                MomentAuthor.USER -> "USER"
                MomentAuthor.ASSISTANT -> "ASSISTANT"
            }
            appendLine("Comment [$commentAuthor] ${comment.createdAt.toMomentTimeLabel()}: ${comment.content.take(260)}")
        }
        appendLine()
    }

    private suspend fun Conversation.withSelectedImage(quote: MessageQuote): Conversation {
        val source = quote.sourceNodeId ?: return this
        if (!hasUnloadedCompressedNodes || quote.sourceConversationId != id ||
            source !in compressedMessageNodeIds || messageNodes.any { it.id == source }
        ) return this
        val node = conversationRepo.getHistoryNodes(id, listOf(source)).singleOrNull() ?: return this
        // This detached lookup must never enter session state or a tool's searchable history.
        return copy(messageNodes = listOf(node) + messageNodes)
    }

    private fun checkInvalidMessages(conversationId: Uuid) {
        sessions[conversationId]?.updateInitializedState(Conversation::repairInvalidMessageNodes)
    }

    private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}"""
                )
            ),
            approvalState = ToolApprovalState.Denied("Generation cancelled by user")
        )
    }

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false
    ) {
        val shouldGenerate = when {
            force -> true
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return

        runCatching {
            val settings = settingsStore.settingsFlow.first()
            val model = settings.findModelById(settings.titleModelId) ?: return
            val provider = model.findProvider(settings.providers) ?: return

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.messagesForGeneration()
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText() })
                    ),
                ),
                params = TextGenerationParams(
                    model = model,
                    reasoningLevel = ReasoningLevel.OFF,
                ),
            )

            // 生成完，conversation可能不是最新了，因此需要重新获取
            conversationPersistence.updateStoredConversation(conversationId, metadataOnly = true) { current ->
                if (!force && current.title.isNotBlank()) current else current.copy(
                    title = result.choices[0].message?.toText()?.trim() ?: "",
                )
            }
        }.onFailure {
            Logging.log(TAG, "generateConversationTitle failed: ${it.safeFailureDiagnostic()}")
            addError(
                error = it,
                conversationId = conversationId,
                title = context.getString(R.string.error_title_generate_title),
                solution = ChatErrorSolution.CheckTitleModelSettings,
            )
        }
    }

    // ---- 生成建议 ----

    suspend fun generateSuggestion(conversationId: Uuid, conversation: Conversation) {
        runCatching {
            val settings = settingsStore.settingsFlow.first()
            val model = settings.findModelById(settings.suggestionModelId) ?: return
            val provider = model.findProvider(settings.providers) ?: return

            sessions[conversationId]?.let { session ->
                updateConversationState(conversationId) { it.copy(chatSuggestions = emptyList()) }
            }

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        settings.suggestionPrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.messagesForGeneration()
                                .takeLast(8).joinToString("\n\n") { it.summaryAsText() }),
                    )
                ),
                params = TextGenerationParams(
                    model = model,
                    reasoningLevel = ReasoningLevel.OFF,
                ),
            )
            val suggestions =
                result.choices[0].message?.toText()?.split("\n")?.map { it.trim() }
                    ?.filter { it.isNotBlank() } ?: emptyList()

            conversationPersistence.updateStoredConversation(conversationId, metadataOnly = true) { current ->
                current.copy(chatSuggestions = suggestions.take(10))
            }
        }.onFailure {
            Logging.log(TAG, "generateChatSuggestions failed: ${it.safeFailureDiagnostic()}")
        }
    }

    // ---- 压缩对话历史 ----

    internal suspend fun upsertMcpTaskRecord(
        conversationId: Uuid,
        assistant: Assistant,
        taskId: String,
        replyMessage: UIMessage?,
        canUpdate: (McpTaskRecord?) -> Boolean,
        canDeliver: () -> Boolean,
        transform: (McpTaskRecord?, Boolean) -> McpTaskRecord,
    ) = conversationPersistence.upsertMcpTaskRecord(
        conversationId, assistant, taskId, replyMessage, canUpdate, canDeliver, transform,
    )

    internal fun notifyMcpTaskReply(
        conversationId: Uuid,
        assistant: Assistant,
        reply: UIMessage,
        continuesReplyGroup: Boolean,
    ): String {
        if (!settingsStore.settingsFlow.value.displaySetting.enableNotificationOnMessageGeneration) return "disabled"
        if (unreadTracker.isConversationVisible(conversationId)) return "visible"
        // Notification failure must not cause a committed round to be retried.
        return try {
            val sender = assistant.name.ifBlank { context.getString(R.string.assistant_page_default_assistant) }
            if (NotificationUtil.notifyMcpTaskReply(context, conversationId, sender, reply.toText(), continuesReplyGroup)) {
                "sent"
            } else "permission_denied"
        } catch (_: Exception) {
            "failed"
        }
    }

    internal suspend fun finishMcpTaskRecord(conversationId: Uuid, taskId: String) {
        var closed: McpTaskRecord? = null
        conversationPersistence.updateStoredConversation(conversationId, taskId = taskId) { current ->
            val task = current.standaloneMcpTaskRecord(taskId)
            if (task == null || !task.active) current else {
                val ended = task.copy(active = false, endedAtMs = System.currentTimeMillis())
                closed = ended
                current.withMcpTaskRecord(ended)
            }
        }
        val task = closed ?: return
        if (task.summaryEdited || (task.steps.isEmpty() && task.rollingNotes.isEmpty() &&
                task.archivedNotes.isEmpty() && task.archivedActions.isEmpty())) return
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            compressTask(conversationId, taskId, expected = task)
        }
    }

    suspend fun compressMcpTaskRecord(
        conversationId: Uuid,
        taskId: String,
        force: Boolean = false,
        expected: McpTaskRecord? = null,
    ): Result<Unit> = compressTask(conversationId, taskId, expected, force)

    private suspend fun compressTask(
        conversationId: Uuid,
        taskId: String,
        expected: McpTaskRecord?,
        force: Boolean = false,
    ): Result<Unit> = taskSummaryJobs.runOnce(conversationId, taskId) {
        withContext(Dispatchers.IO) {
            val session = acquireSession(conversationId)
            // Loading a background window must not switch the foreground assistant.
            val base = session.releaseAfter {
                val stored = session.initializeState { checkNotNull(conversationPersistence.loadPersistedConversation(session, allowPartial = true)) }
                stored.copy(messageNodes = stored.visibleMessageNodes)
            }
            summarizeMcpTaskRecord(
                base, taskId, expected,
                force = force,
                generate = { task, stats ->
                    val settings = settingsStore.settingsFlow.first()
                    val assistant = checkNotNull(settings.getAssistantById(base.assistantId))
                    providerManager.generateMcpTaskSummary(
                        settings, task, CompressionSpeakers.from(settings.displaySetting.userNickname, assistant.name),
                        compressionReferences(settings, assistant, base),
                        settings.findModelById(assistant.chatModelId ?: settings.chatModelId),
                        force, stats,
                    )
                },
                save = { update -> conversationPersistence.saveMcpTaskSummary(conversationId, taskId, update) },
                report = { task, success, stats -> reportTaskSummary(conversationId, task, success, stats) },
            )
        }
    }

    suspend fun updateMcpTaskRecordSummary(conversationId: Uuid, taskId: String, summary: String) {
        conversationPersistence.saveMcpTaskSummary(conversationId, taskId) { current ->
            val task = checkNotNull(current.standaloneMcpTaskRecord(taskId)) { "任务记录不存在" }
            current.withMcpTaskRecord(task.withTaskSummary(summary, edited = true))
        }
    }

    suspend fun deleteMcpTaskRecord(conversationId: Uuid, taskId: String) {
        mutateConversation(conversationId) { current ->
            current.copy(messageNodes = current.messageNodes.filterNot {
                it.currentMessage.mcpTaskRecord()?.taskId == taskId
            })
        }
    }

    suspend fun compressVoiceCallRecord(
        conversationId: Uuid,
        callId: String,
    ): Result<Unit> = runCatching {
        val settings = settingsStore.settingsFlow.first()
        initializeConversation(conversationId)
        val base = getConversationFlow(conversationId).value.let {
            it.withEffectiveTime(settings.getAssistantById(it.assistantId))
        }
        val visible = base.copy(messageNodes = base.visibleMessageNodes)
        val record = visible.standaloneVoiceCallRecord(callId)
            ?: throw IllegalStateException("通话记录不存在或不可压缩")
        if (!record.summary.isNullOrBlank()) return@runCatching

        val messageIds = record.messageIds
        val callMessages = visible.currentMessages.filter { message ->
            message.id.toString() in messageIds &&
                (message.role == MessageRole.USER || message.role == MessageRole.ASSISTANT)
        }
        if (callMessages.isEmpty()) throw IllegalStateException("通话记录没有可压缩的对话内容")

        val assistant = checkNotNull(settings.getAssistantById(base.assistantId))
        val speakers = CompressionSpeakers.from(settings.displaySetting.userNickname, assistant.name)
        val summary = providerManager.generateVoiceCallSummary(
            context, settings, callMessages, speakers, compressionReferences(settings, assistant, base),
            settings.findModelById(assistant.chatModelId ?: settings.chatModelId),
            timeMode = base.compressionTimeMode,
        )
        currentCoroutineContext().ensureActive()
        var saved = false
        mutateConversation(conversationId) { current ->
            val latestVisible = current.copy(messageNodes = current.visibleMessageNodes)
            val latestRecord = latestVisible.standaloneVoiceCallRecord(callId)
            if (current.withEffectiveTime(settingsStore.settingsFlow.value.getAssistantById(current.assistantId)).compressionTimeMode != base.compressionTimeMode ||
                latestRecord == null || !latestRecord.summary.isNullOrBlank() ||
                latestRecord.messageIds != messageIds ||
                latestVisible.currentMessages.filter { it.id.toString() in messageIds &&
                    (it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT)
                } != callMessages
            ) {
                current
            } else {
                current.withStandaloneVoiceCallSummary(callId, summary)?.also { saved = true } ?: current
            }
        }
        if (!saved) throw IllegalStateException("通话记录已变化，摘要未保存")
    }.onFailure { if (it is CancellationException) throw it }

    private suspend fun compressionReferences(
        settings: Settings,
        assistant: Assistant,
        conversation: Conversation,
    ) = compressionKnownContext(
        settings, assistant, conversation,
        if (assistant.enableMemory) memoryRepository.getMemories(MemoryScope.assistant(assistant.id)) else emptyList(),
        if (assistant.enabledSkills.isNotEmpty()) skillManager.listSkills() else emptyList(),
        settings.findModelById(assistant.chatModelId ?: settings.chatModelId)?.modelId,
        readSkillBody = skillManager::readSkillBody,
    )

    private fun compressionWorkflow(
        settings: Settings,
        assistant: Assistant,
        speakers: CompressionSpeakers,
        timeMode: me.rerere.rikkahub.data.model.CompressionTimeMode,
    ): StructuredSummaryWorkflow {
        val generator = CompressionTextGenerator(
            providerManager, settings, speakers, settings.findModelById(assistant.chatModelId ?: settings.chatModelId),
        )
        val legacy = ConversationCompressionWorkflow(
            timeMode = timeMode,
            estimateInput = { request ->
                estimateCompressionTokens(renderCompressionPrompt(settings, request.content, request.targetTokens,
                    request.additionalContext, requiredInstructions = request.requiredInstructions, speakers = speakers))
            },
            generate = { request -> generator.generate(request.content, request.targetTokens,
                request.additionalContext, request.requiredInstructions) },
        )
        return StructuredSummaryWorkflow(legacy, speakers, timeMode = timeMode, generate = generator::generateRawPrompt)
    }

    suspend fun ensureFullHistoryLoaded(conversationId: Uuid) {
        conversationPersistence.ensureFullHistoryLoaded(conversationId)
    }

    suspend fun undoLastCompression(conversationId: Uuid): Result<Unit> = runCatching {
        initializeConversation(conversationId)
        ensureFullHistoryLoaded(conversationId)
        val session = getOrCreateSession(conversationId)
        val assistantId = session.state.value.assistantId
        compressionMemoryWriter.withMemoryLock(assistantId) {
            withContext(NonCancellable) {
                val undone = mutateConversation(conversationId) { latest ->
                    check(latest.assistantId == assistantId) { context.getString(R.string.compression_undo_unavailable) }
                    session.undoCompressionState(
                        latest, context.getString(R.string.compression_undo_busy),
                        context.getString(R.string.compression_undo_unavailable),
                    )
                }
                val pending = undone.compressionUndoSnapshot
                if (pending?.memoryRollbackPending == true) {
                    // Leave the journal durable until both the memory rollback and unlinking succeed.
                    compressionMemoryWriter.rollback(pending.memoryChanges)
                    mutateConversation(conversationId) { latest ->
                        if (latest.compressionUndoSnapshot == pending) latest.copy(compressionUndoSnapshot = null)
                        else latest
                    }
                }
            }
        }

        Unit
    }.onFailure {
        if (it is CancellationException) throw it
        compressionDiagnostics.recordFailure("compression_failed", it)
    }

    // Legacy archives without undo evidence need one local reconciliation before
    // creating a verifiable undo point. They never become model input.
    private suspend fun prepareSummaryBase(session: ConversationSession): Conversation {
        val current = session.initializeState {
            checkNotNull(conversationPersistence.loadPersistedConversation(session, allowPartial = true))
        }
        if (current.hasUnloadedCompressedNodes &&
            current.compressionUndoSnapshot?.sourceFingerprints?.keys?.containsAll(current.compressedMessageNodeIds) != true
        ) ensureFullHistoryLoaded(session.id)
        return session.state.value
    }

    suspend fun deduplicateCompressedSummary(conversationId: Uuid): Result<String> = withContext(Dispatchers.IO) {
        val session = acquireSession(conversationId)
        session.releaseAfter {
            val outcome = runCatching {
                val stored = prepareSummaryBase(session)
                val settings = settingsStore.settingsFlowRaw.first()
                val assistant = checkNotNull(settings.getAssistantById(stored.assistantId))
                val base = stored.withEffectiveTime(assistant)
                val summary = requireNotNull(base.compressedSummary?.takeIf { it.isNotBlank() })
                val speakers = CompressionSpeakers.from(settings.displaySetting.userNickname, assistant.name)
                compressionMemoryWriter.withMemoryLock(assistant.id) {
                    check(session.state.value.compressionUndoSnapshot?.memoryRollbackPending != true) {
                        context.getString(R.string.compression_undo_pending)
                    }
                    val known = compressionReferences(settingsStore.settingsFlowRaw.first(), assistant, base)
                    val result = compressionWorkflow(settings, assistant, speakers, base.compressionTimeMode).deduplicate(
                        summary, base.compressedSummaryStateJson, known,
                    )

                    saveCompression(base, assistant, speakers, result) { current ->
                        current.withCleanedSummary(base, result.summary, result.stateJson)
                            ?.withCompressionUndoSnapshotFrom(base)
                    }
                    result.summary
                }
            }
            outcome.onFailure {
                if (it is CancellationException) throw it
                compressionDiagnostics.recordFailure("compression_failed", it)
            }
        }
    }

    suspend fun compressConversation(
        conversationId: Uuid,
        keepRecentMessages: Int = 32,
        compressVisibleNodes: Boolean = true,
        protectedTrailingNodeCount: Int = 0,
        taskCutoff: UIMessage? = null,
    ): Result<Unit> = runCompression(
        conversationId, keepRecentMessages, compressVisibleNodes,
        protectedTrailingNodeCount, taskCutoff, CompressionSource.MANUAL, null,
    )

    private class CompressionAttempt(val source: CompressionSource, plan: AutoCompressionPlan?) {
        var estimatedTokens = plan?.estimatedTokens ?: 0L
        var triggerTokens = plan?.triggerTokens ?: 0
        var committedCount: Int? = null
    }

    private suspend fun runCompression(
        conversationId: Uuid,
        keepRecentMessages: Int,
        compressVisibleNodes: Boolean,
        protectedTrailingNodeCount: Int = 0,
        taskCutoff: UIMessage?,
        source: CompressionSource,
        plan: AutoCompressionPlan?,
    ): Result<Unit> {
        val attempt = CompressionAttempt(source, plan)
        val session = getOrCreateSession(conversationId)
        val execute: suspend () -> Result<Unit> = {
            val start = System.nanoTime()
            val result = performCompression(
                conversationId, keepRecentMessages, compressVisibleNodes,
                protectedTrailingNodeCount, taskCutoff, attempt,
            )
            // A cancellation after the non-cancellable database commit must not hide a completed compression.
            val count = attempt.committedCount
            val outcome = when {
                count != null -> "success"
                result.exceptionOrNull() is CancellationException -> "cancelled"
                else -> "failed"
            }
            compressionDiagnostics.recordCompression(
                source, attempt.estimatedTokens, attempt.triggerTokens, count ?: 0,
                (System.nanoTime() - start) / 1_000_000L, outcome,
            )
            if (plan != null && count != null) session.compressionCompleted.tryEmit(count)
            result
        }
        return if (plan == null) execute()
        else session.runAutoCompression(source, plan.estimatedTokens, plan.triggerTokens, execute)
    }

    private suspend fun performCompression(
        conversationId: Uuid,
        keepRecentMessages: Int,
        compressVisibleNodes: Boolean,
        protectedTrailingNodeCount: Int,
        taskCutoff: UIMessage?,
        attempt: CompressionAttempt,
    ): Result<Unit> = runCatching {
        initializeConversation(conversationId)
        val settings = settingsStore.settingsFlowRaw.first()
        val stored = prepareSummaryBase(getOrCreateSession(conversationId)).normalizeCompressionState()
        val compressionAssistant = checkNotNull(settings.getAssistantById(stored.assistantId))
        val compressionBase = stored.withEffectiveTime(compressionAssistant)
        val chatModel = settings.findModelById(compressionAssistant.chatModelId ?: settings.chatModelId)
        val config = compressionAssistant.compressionFor(compressionBase)
        val compressionBudget = resolveCompressionContextBudget(settings, chatModel, config)
        if (attempt.source == CompressionSource.MANUAL) {
            attempt.estimatedTokens = currentCompressionContextTokens(
                compressionBase, estimateStaticContextOverheadTokens(settings, compressionAssistant, compressionBase, context), context,
            )
            attempt.triggerTokens = effectiveAutoCompressionTriggerTokens(
                compressionBudget, chatModelSafetyTriggerTokens(chatModel), config,
            )
        }
        val expectedSummary = compressionBase.compressedSummary
        val expectedCompressedNodeIds = compressionBase.compressionContextNodeIds

        val speakers = CompressionSpeakers.from(settings.displaySetting.userNickname, compressionAssistant.name)

        val visibleNodes = compressionBase.visibleMessageNodes
        val effectiveKeepRecentMessages = effectiveCompressionKeepRecentMessages(keepRecentMessages)
            .coerceAtLeast(protectedTrailingNodeCount)

        val selection = compressionBase.selectCompressionHistory(effectiveKeepRecentMessages, compressVisibleNodes, taskCutoff)
        val nodesToCompress = selection.nodes
        val messagesToCompress = selection.messages
        if (messagesToCompress.isEmpty()) {
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        }
        require(nodesToCompress.none { node ->
            node.currentMessage.getTools().any { it.isPending || it.canResumeExecution }
        }) { "Cannot compress messages with unfinished tools" }
        val protectedIds = visibleNodes.takeLast(protectedTrailingNodeCount.coerceAtLeast(0)).mapTo(mutableSetOf()) { it.id }
        require(nodesToCompress.none { it.id in protectedIds }) { "Cannot compress the active turn" }
        val summaryRange = when {
            compressionBase.compressionTimeMode == me.rerere.rikkahub.data.model.CompressionTimeMode.STORY_TIME -> "unspecified story time"
            compressionBase.hasUnloadedCompressedNodes -> compressionBase.compressionUndoSnapshot?.let {
                if (it.firstDate != null && it.lastDate != null) "${it.firstDate} to ${it.lastDate}" else null
            } ?: "unknown"
            else -> compressionBase.messageNodes.filter { it.id in expectedCompressedNodeIds }
                .map { it.currentMessage.createdAt.date }
                .let { dates -> if (dates.isEmpty()) "unknown" else "${dates.min()} to ${dates.max()}" }
        }
        val compressionToday = kotlin.time.Clock.System.now()
            .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault()).date
        val maxInputTokens = minOf(
            COMPRESSION_FACT_INPUT_TOKENS,
            compressionBudget.autoCompressTriggerTokens,
        ).coerceAtLeast(MIN_COMPRESSION_FACT_INPUT_TOKENS)
        val nodeIdsToCompress = nodesToCompress.mapTo(mutableSetOf()) { it.id }
        compressionMemoryWriter.withMemoryLock(compressionBase.assistantId) {
            check(getConversationFlow(conversationId).value.compressionUndoSnapshot?.memoryRollbackPending != true) {
                context.getString(R.string.compression_undo_pending)
            }
            val knownContext = compressionReferences(settings, compressionAssistant, compressionBase)
            val compressionResult = compressionWorkflow(settings, compressionAssistant, speakers, compressionBase.compressionTimeMode).compress(
                messageTexts = renderConversationCompressionMessages(
                    messagesToCompress,
                    compressionToday,
                    speakers,
                    compressionBase.compressionTimeMode,
                    audioTranscriptResolver = { AudioTranscriptCache.getTranscriptSync(context, it) },
                ),
                previousSummary = expectedSummary,
                previousStateJson = compressionBase.compressedSummaryStateJson,
                previousSummaryRange = summaryRange,
                additionalInstructions = "",
                known = knownContext,
                maxInputTokens = maxInputTokens,
                today = compressionToday,
            )
            saveCompression(compressionBase, compressionAssistant, speakers, compressionResult) { current ->
                current.withCompressionResultIfBaseUnchanged(
                    expectedSummary = expectedSummary,
                    expectedTimeMode = compressionBase.compressionTimeMode,
                    expectedCompressedNodeIds = expectedCompressedNodeIds,
                    newSummary = compressionResult.summary,
                    expectedSummaryStateJson = compressionBase.compressedSummaryStateJson,
                    newSummaryStateJson = compressionResult.stateJson,
                    nodeIdsToCompress = nodeIdsToCompress,
                    newAutoCompressConfig = null,
                    expectedMessages = nodesToCompress.associate { it.id to it.currentMessage },
                )?.copy(chatSuggestions = emptyList())
            }
            attempt.committedCount = nodeIdsToCompress.size
        }
    }.onFailure {
        if (it is CancellationException) throw it
        compressionDiagnostics.recordFailure("compression_failed", it)
    }

    private suspend fun saveCompression(
        base: Conversation,
        assistant: Assistant,
        speakers: CompressionSpeakers,
        result: ConversationCompressionResult,
        update: (Conversation) -> Conversation?,
    ) {
        val conversationId = base.id
        val memoryChanges = commitCompressionArchive(
            write = { changes ->
                if (assistant.enableMemory || assistant.enableEmergentMemory) {
                    compressionMemoryWriter.writeExpiredEntries(base, assistant, speakers, result.expiredEntries, changes)
                }
            },
            rollback = compressionMemoryWriter::rollback,
        ) { snapshot ->
            conversationPersistence.updateSummary(conversationId) { latest ->
                check(latest.assistantId == base.assistantId && latest.customSystemPrompt == base.customSystemPrompt)
                val owner = settingsStore.settingsFlow.value.getAssistantById(latest.assistantId)
                val updated = checkNotNull(update(latest.withEffectiveTime(owner))) {
                    "Conversation changed during compression"
                }
                updated.copy(compressionUndoSnapshot = checkNotNull(updated.compressionUndoSnapshot)
                    .copy(memoryChanges = snapshot))
            }
        }
        if (memoryChanges.isNotEmpty()) {
            val notice = CompressionMemoryNotice(
                conversationId = conversationId,
                longAdded = memoryChanges.count { it is CompressionMemoryUndoChange.LongTerm && it.beforeContent == null },
                longUpdated = memoryChanges.count { it is CompressionMemoryUndoChange.LongTerm && it.beforeContent != null },
                emergentAdded = memoryChanges.count { it is CompressionMemoryUndoChange.Emergent && it.beforeEntry == null },
                emergentUpdated = memoryChanges.count { it is CompressionMemoryUndoChange.Emergent && it.beforeEntry != null },
            )
            if (notice.hasChanges) _compressionMemoryNoticeFlow.tryEmit(notice)
        }
    }

    private suspend fun autoCompressConversationIfNeeded(
        conversationId: Uuid,
        conversation: Conversation,
        taskCutoff: UIMessage? = null,
    ) {
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
        val config = assistant.compressionFor(conversation)
        val chatModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
        val budget = resolveCompressionContextBudget(settings, chatModel, config)
        val fixedOverheadTokens = estimateStaticContextOverheadTokens(settings, assistant, conversation, context)
        val plan = autoCompressionPlan(
            conversation,
            config,
            budget,
            chatModelSafetyTriggerTokens(chatModel),
            fixedOverheadTokens = fixedOverheadTokens,
            context = context,
        ) ?: return
        val keepRecentMessages = plan.keepRecentMessages

        runCompression(
            conversationId = conversationId,
            source = CompressionSource.PRE_SEND_AUTO,
            plan = plan,
            keepRecentMessages = keepRecentMessages,
            compressVisibleNodes = plan.compressVisibleNodes,
            taskCutoff = taskCutoff,
        ).onFailure {
            if (it is CancellationException) throw it
            // 自动压缩是后台优化：失败时只记录日志、跳过本次压缩，不弹错误卡片打断聊天。
            Logging.log(TAG, "autoCompressConversationIfNeeded: ${it.safeFailureDiagnostic()}")
        }
    }

    // ---- 通知 ----

    private fun startBackgroundGenerationIfNeeded() {
        if (sessions.values.none { it.getJob()?.isActive == true }) return
        ChatGenerationForegroundService.start(context)
    }

    private fun sendGenerationDoneNotification(conversationId: Uuid, senderName: String) {
        // 先取消 Live Update 通知
        cancelLiveUpdateNotification(conversationId)

        val conversation = getConversationFlow(conversationId).value
        context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = 1
        ) {
            title = senderName
            content = conversation.currentMessages.lastOrNull()?.toText()?.take(50)?.trim() ?: ""
            autoCancel = true
            useDefaults = true
            category = NotificationCompat.CATEGORY_MESSAGE
            contentIntent = getPendingIntent(context, conversationId)
        }
    }

    private fun getLiveUpdateNotificationId(conversationId: Uuid): Int {
        return conversationId.hashCode() + 10000
    }

    private fun sendLiveUpdateNotification(
        conversationId: Uuid,
        messages: List<UIMessage>,
        senderName: String
    ) {
        val lastMessage = messages.lastOrNull() ?: return
        val parts = lastMessage.parts

        // 确定当前状态
        val (chipText, statusText, contentText) = determineNotificationContent(parts)

        context.sendNotification(
            channelId = CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            notificationId = getLiveUpdateNotificationId(conversationId)
        ) {
            title = senderName
            content = contentText
            subText = statusText
            ongoing = true
            onlyAlertOnce = true
            category = NotificationCompat.CATEGORY_PROGRESS
            useBigTextStyle = true
            contentIntent = getPendingIntent(context, conversationId)
            requestPromotedOngoing = true
            shortCriticalText = chipText
        }
    }

    private fun determineNotificationContent(parts: List<UIMessagePart>): Triple<String, String, String> {
        // 检查最近的 part 来确定状态
        val lastReasoning = parts.filterIsInstance<UIMessagePart.Reasoning>().lastOrNull()
        val lastTool = parts.filterIsInstance<UIMessagePart.Tool>().lastOrNull()
        val lastText = parts.filterIsInstance<UIMessagePart.Text>().lastOrNull()

        return when {
            // 正在执行工具
            lastTool != null && !lastTool.isExecuted -> {
                val toolName = lastTool.toolName.removePrefix("mcp__")
                Triple(
                    context.getString(R.string.notification_live_update_chip_tool),
                    context.getString(R.string.notification_live_update_tool, toolName),
                    lastTool.input.take(100)
                )
            }
            // 正在思考（Reasoning 未结束）
            lastReasoning != null && lastReasoning.finishedAt == null -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_thinking),
                    context.getString(R.string.notification_live_update_thinking),
                    lastReasoning.reasoning.takeLast(200)
                )
            }
            // 正在写回复
            lastText != null -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_writing),
                    context.getString(R.string.notification_live_update_writing),
                    lastText.text.takeLast(200)
                )
            }
            // 默认状态
            else -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_writing),
                    context.getString(R.string.notification_live_update_title),
                    ""
                )
            }
        }
    }

    private fun cancelLiveUpdateNotification(conversationId: Uuid) {
        context.cancelNotification(getLiveUpdateNotificationId(conversationId))
    }

    private fun getPendingIntent(context: Context, conversationId: Uuid): PendingIntent {
        val intent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("conversationId", conversationId.toString())
        }
        return PendingIntent.getActivity(
            context,
            conversationId.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    // ---- 对话状态更新 ----

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        sessions[conversationId]?.updateInitializedState { current ->
            update(current).normalizeCompressionState()
        }
    }

    internal fun updateFavoriteMarker(conversationId: Uuid, nodeId: Uuid, favorited: Boolean) {
        updateConversationState(conversationId) { conversation ->
            conversation.copy(messageNodes = conversation.messageNodes.map { node ->
                if (node.id == nodeId) node.copy(isFavorite = favorited) else node
            })
        }
    }

    internal fun applyRestoredFavorite(favorite: FavoriteEntity?): Boolean {
        if (favorite == null) return false
        NodeFavoriteAdapter.decodeRef(favorite)?.let { ref ->
            updateFavoriteMarker(ref.conversationId, ref.nodeId, favorited = true)
        }
        return true
    }

    internal suspend fun mutateMetadata(id: Uuid, update: (Conversation) -> Conversation) =
        conversationPersistence.mutateMetadata(id, update)

    internal suspend fun mutateMessage(id: Uuid, messageId: Uuid, update: (Conversation) -> Conversation) =
        conversationPersistence.mutateMessage(id, messageId, update)

    internal suspend fun mutateNode(id: Uuid, nodeId: Uuid, update: (Conversation) -> Conversation) =
        conversationPersistence.mutateNode(id, nodeId, update)

    suspend fun mutateConversation(conversationId: Uuid, update: (Conversation) -> Conversation): Conversation =
        conversationPersistence.mutateConversation(conversationId, update)

    suspend fun bindEmergentMemoryLorebook(base: Conversation, assistant: Assistant, bookId: Uuid) {
        val ownerKey = base.emergentMemoryTarget(assistant).ownerKey
        conversationPersistence.updateStoredConversation(base.id, metadataOnly = true) { latest ->
            if (latest.assistantId == assistant.id && latest.customSystemPrompt == base.customSystemPrompt &&
                latest.emergentMemoryTarget(assistant).ownerKey == ownerKey
            ) {
                latest.copy(lorebookIds = latest.lorebookIds + bookId)
            } else latest
        }
    }

    suspend fun deleteAssistantAlbumImage(image: AssistantAlbumImage): Boolean =
        conversationPersistence.deleteAssistantAlbumImage(image) {
            val uri = image.imageUrl.toUri()
            sessions.values.any { session -> uri in session.state.value.files }
        }

    suspend fun persistConversation(conversationId: Uuid) = conversationPersistence.persistConversation(conversationId)

    private suspend fun updateStoredConversation(conversationId: Uuid, update: (Conversation) -> Conversation) =
        conversationPersistence.updateStoredConversation(conversationId, update = update)

    suspend fun appendExternalMessage(
        conversationId: Uuid,
        assistant: Assistant,
        message: UIMessage,
        createIfMissing: Boolean = false,
        canAppend: suspend () -> Boolean,
    ): Boolean = conversationPersistence.appendExternalMessage(conversationId, assistant, message, createIfMissing, canAppend)

    internal suspend fun deleteOwnedConversation(id: Uuid, owner: String): Int {
        stopGeneration(id)
        return conversationPersistence.deleteOwnedConversation(id, owner)
    }

    internal suspend fun trashConversation(conversation: Conversation, fallbackTitle: String): RecycleBinEntry? {
        stopGeneration(conversation.id)
        return conversationPersistence.trashConversation(conversation, fallbackTitle)
    }

    internal suspend fun restoreTrashedConversation(id: String): Boolean =
        conversationPersistence.restoreTrashedConversation(id) {
            settingsStore.withCurrentSettings { settings ->
                listOfNotNull(
                    conversationRepo.restoreTrashedConversation(id, settings.assistants.map { it.id.toString() }.toSet()),
                )
            }.singleOrNull()
        }

    suspend fun deleteConversation(conversation: Conversation, deleteFiles: Boolean = true): Conversation {
        stopGeneration(conversation.id)
        return conversationPersistence.deleteConversation(conversation, deleteFiles)
    }

    suspend fun restoreConversation(conversation: Conversation) = conversationPersistence.restoreConversation(conversation)

    suspend fun finishConversationDeletion(conversation: Conversation) = conversationPersistence.finishConversationDeletion(conversation)

    // ---- 翻译消息 ----

    private val translations = TranslationRequests()

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        launchWithConversationReference(conversationId) {
            try {
                translations.run(
                    TranslationTarget(conversationId, message.id, "message"),
                    clear = {
                        updateTranslationField(conversationId, message.id, null)
                        persistConversation(conversationId)
                    },
                ) { started ->
                    val settings = settingsStore.settingsFlow.first()
                    val loadingText = context.getString(R.string.translating)
                    val currentMessage = getConversationFlow(conversationId).value.messageNodes
                        .asSequence()
                        .flatMap { it.messages.asSequence() }
                        .firstOrNull { it.id == message.id }

                    // A saved translation is the cache for this message. The clear action is
                    // the explicit opt-in to translate it again.
                    if (currentMessage?.translation?.let {
                            it.isNotBlank() && it != loadingText
                        } == true
                    ) {
                        return@run
                    }

                    val sourceMessage = currentMessage ?: message
                    val messageText = sourceMessage.parts.filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n\n") { it.text }
                        .trim()

                    if (messageText.isBlank()) return@run
                    started()

                    // Set loading state for translation
                    updateTranslationField(conversationId, message.id, loadingText)

                    generationHandler.translateText(
                        settings = settings,
                        sourceText = messageText,
                        targetLanguage = targetLanguage
                    ) { translatedText ->
                        // Update translation field in real-time
                        updateTranslationField(conversationId, message.id, translatedText)
                    }.collect { /* Final translation already handled in onStreamUpdate */ }

                    // Save the conversation after translation is complete
                    persistConversation(conversationId)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    fun translateVoiceCallBubble(
        conversationId: Uuid,
        message: UIMessage,
        bubbleKey: String,
        sourceText: String,
        targetLanguage: Locale,
    ) {
        launchWithConversationReference(conversationId) {
            try {
                translations.run(
                    TranslationTarget(conversationId, message.id, "bubble:$bubbleKey"),
                    clear = {
                        updateVoiceCallTranslationField(conversationId, message.id, bubbleKey, null)
                        persistConversation(conversationId)
                    },
                ) { started ->
                    val settings = settingsStore.settingsFlow.first()
                    val loadingText = context.getString(R.string.translating)
                    val currentMessage = getConversationFlow(conversationId).value.messageNodes
                        .asSequence()
                        .flatMap { it.messages.asSequence() }
                        .firstOrNull { it.id == message.id }
                    val cachedTranslation = currentMessage?.voiceCallTranslations?.get(bubbleKey)
                    if (cachedTranslation?.isNotBlank() == true && cachedTranslation != loadingText) {
                        return@run
                    }
                    if (sourceText.isBlank()) return@run
                    started()

                    updateVoiceCallTranslationField(conversationId, message.id, bubbleKey, loadingText)
                    var translationEmitted = false
                    generationHandler.translateText(
                        settings = settings,
                        sourceText = sourceText,
                        targetLanguage = targetLanguage,
                    ) { translatedText ->
                        translationEmitted = true
                        updateVoiceCallTranslationField(
                            conversationId = conversationId,
                            messageId = message.id,
                            bubbleKey = bubbleKey,
                            translationText = translatedText.sanitizeVoiceCallTextForTranslation(),
                        )
                    }.collect { }

                    if (!translationEmitted) {
                        updateVoiceCallTranslationField(
                            conversationId = conversationId,
                            messageId = message.id,
                            bubbleKey = bubbleKey,
                            translationText = null,
                        )
                    }
                    persistConversation(conversationId)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    fun translateChatVoiceSegment(
        conversationId: Uuid,
        message: UIMessage,
        segmentIndex: Int,
        sourceText: String,
        targetLanguage: Locale,
    ) {
        launchWithConversationReference(conversationId) {
            try {
                translations.run(
                    TranslationTarget(conversationId, message.id, "segment:$segmentIndex"),
                    clear = {
                        updateChatVoiceSegmentTranslation(conversationId, message.id, segmentIndex, null)
                        persistConversation(conversationId)
                    },
                ) { started ->
                    val settings = settingsStore.settingsFlow.first()
                    val loadingText = context.getString(R.string.translating)
                    val currentMessage = getConversationFlow(conversationId).value.messageNodes
                        .asSequence()
                        .flatMap { it.messages.asSequence() }
                        .firstOrNull { it.id == message.id }
                    val cachedTranslation = currentMessage
                        ?.chatVoiceReply()
                        ?.segments
                        ?.getOrNull(segmentIndex)
                        ?.translation
                    if (cachedTranslation?.isNotBlank() == true && cachedTranslation != loadingText) {
                        return@run
                    }
                    if (sourceText.isBlank()) return@run
                    started()

                    updateChatVoiceSegmentTranslation(
                        conversationId = conversationId,
                        messageId = message.id,
                        segmentIndex = segmentIndex,
                        translationText = loadingText,
                    )
                    generationHandler.translateText(
                        settings = settings,
                        sourceText = sourceText,
                        targetLanguage = targetLanguage,
                    ) { translatedText ->
                        updateChatVoiceSegmentTranslation(
                            conversationId = conversationId,
                            messageId = message.id,
                            segmentIndex = segmentIndex,
                            translationText = translatedText,
                        )
                    }.collect { }
                    persistConversation(conversationId)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    private fun updateTranslationField(
        conversationId: Uuid,
        messageId: Uuid,
        translationText: String?
    ) {
        updateConversationState(conversationId) { currentConversation ->
            val updatedNodes = currentConversation.messageNodes.map { node ->
                if (node.messages.any { it.id == messageId }) {
                    val updatedMessages = node.messages.map { msg ->
                        if (msg.id == messageId) {
                            msg.copy(translation = translationText)
                        } else {
                            msg
                        }
                    }
                    node.copy(messages = updatedMessages)
                } else {
                    node
                }
            }

            currentConversation.copy(messageNodes = updatedNodes)
        }
    }

    private fun updateVoiceCallTranslationField(
        conversationId: Uuid,
        messageId: Uuid,
        bubbleKey: String,
        translationText: String?,
        clearLegacyTranslation: Boolean = false,
        clearAllTranslations: Boolean = false,
    ) {
        updateConversationState(conversationId) { currentConversation ->
            val updatedNodes = currentConversation.messageNodes.map { node ->
                if (node.messages.any { it.id == messageId }) {
                    node.copy(
                        messages = node.messages.map { msg ->
                            if (msg.id == messageId) {
                                val translations = msg.voiceCallTranslations.toMutableMap().apply {
                                    if (translationText.isNullOrBlank()) {
                                        if (clearAllTranslations) clear() else remove(bubbleKey)
                                    } else {
                                        put(bubbleKey, translationText)
                                    }
                                }
                                msg.copy(
                                    translation = if (clearLegacyTranslation) null else msg.translation,
                                    voiceCallTranslations = translations,
                                )
                            } else {
                                msg
                            }
                        }
                    )
                } else {
                    node
                }
            }
            currentConversation.copy(messageNodes = updatedNodes)
        }
    }

    private fun updateChatVoiceSegmentTranslation(
        conversationId: Uuid,
        messageId: Uuid,
        segmentIndex: Int,
        translationText: String?,
    ) {
        updateConversationState(conversationId) { currentConversation ->
            val updatedNodes = currentConversation.messageNodes.map { node ->
                if (node.messages.none { it.id == messageId }) {
                    node
                } else {
                    node.copy(
                        messages = node.messages.map { message ->
                            if (message.id == messageId) {
                                message.updateChatVoiceReplySegment(segmentIndex) { segment ->
                                    segment.copy(
                                        translation = translationText?.takeIf { it.isNotBlank() },
                                        hasInlineTranslation = false,
                                    )
                                }
                            } else {
                                message
                            }
                        }
                    )
                }
            }
            currentConversation.copy(messageNodes = updatedNodes)
        }
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>,
        stickers: List<Sticker> = emptyList(),
    ) {
        if (stickers.isEmpty() && parts.isEmptyInputMessage()) return

        val currentConversation = getConversationFlow(conversationId).value
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(currentConversation.assistantId)
            ?: settings.getCurrentAssistant()
        mutateMessage(conversationId, messageId) { latest ->
            val updatedNodes = latest.messageNodes.map { node ->
                if (!node.messages.any { it.id == messageId }) {
                    return@map node
                }
                val original = node.messages.first { it.id == messageId }
                val processedParts = if (original.role == MessageRole.USER) preprocessUserInputParts(parts, assistant) else parts
                val editedMessage = if (original.chatVoiceReply() != null) {
                    original.withEditedChatVoiceReplyText(processedParts).copy(id = Uuid.random())
                } else UIMessage(role = node.role, parts = processedParts, modelId = original.modelId, quote = original.quote)
                    .withUserStickers(stickers)

                node.copy(
                    messages = node.messages + editedMessage,
                    selectIndex = node.messages.size
                )
            }

            latest.copy(messageNodes = updatedNodes)
        }
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        initializeConversation(conversationId)
        val currentConversation = getConversationFlow(conversationId).value
        val prefix = currentConversation.forkPrefix(messageId)
        val forkCompressionState = currentConversation.compressionStateForFork(prefix.last().id)
        val forkId = Uuid.random()
        val newIds = prefix.associate { it.id to Uuid.random() }

        val copiedFiles = mutableMapOf<String, String>()
        fun copyForkFile(url: String): String {
            if (!url.startsWith("file:")) return url
            return copiedFiles.getOrPut(url) {
                requireNotNull(filesManager.createChatFilesByContents(listOf(url.toUri())).singleOrNull()) {
                    "Cannot copy attachment for the new conversation"
                }.toString()
            }
        }
        val copiedNodes = try {
            prefix.map { sourceNode ->
                sourceNode.copy(
                    id = newIds.getValue(sourceNode.id),
                    messages = sourceNode.messages.map { message ->
                        val forked = message.copyWithForkedFiles(::copyForkFile).snapshotMcpTaskForFork()
                        val quote = forked.quote
                        if (quote?.sourceConversationId != currentConversation.id) forked
                        else forked.copy(quote = quote.sourceNodeId?.let { newIds[it] }?.let {
                            quote.copy(sourceConversationId = forkId, sourceNodeId = it)
                        })
                    }
                )
            }
        } catch (error: Throwable) {
            filesManager.deleteChatFiles(copiedFiles.values.map { it.toUri() })
            throw error
        }
        val forkConversation = Conversation(
            id = forkId,
            assistantId = currentConversation.assistantId,
            messageNodes = copiedNodes,
            customSystemPrompt = currentConversation.customSystemPrompt,
            modeInjectionIds = currentConversation.modeInjectionIds,
            lorebookIds = currentConversation.lorebookIds,
            compressedSummary = forkCompressionState.summary,
            compressedSummaryStateJson = forkCompressionState.summaryStateJson,
            compressedMessageNodeIds = forkCompressionState.compressedNodeIds,
            autoCompressConfig = currentConversation.autoCompressConfig,
            compressionTimeMode = currentConversation.compressionTimeMode,
            compressionTimeModeConfirmed = currentConversation.compressionTimeModeConfirmed,
        )

        mutateConversation(forkConversation.id) { forkConversation }

        return forkConversation
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        mutateNode(conversationId, nodeId) { currentConversation ->
            val targetNode = currentConversation.messageNodes.firstOrNull { it.id == nodeId }
                ?: throw NoSuchElementException("Message node not found")

            if (selectIndex !in targetNode.messages.indices) {
                throw IllegalArgumentException("Invalid selectIndex")
            }

            if (targetNode.selectIndex == selectIndex) {
                return@mutateNode currentConversation
            }

            val updatedNodes = currentConversation.messageNodes.map { node ->
                if (node.id == nodeId) {
                    node.copy(selectIndex = selectIndex)
                } else {
                    node
                }
            }

            currentConversation.copy(messageNodes = updatedNodes)
        }
    }

    suspend fun deleteVoiceCallRecord(
        conversationId: Uuid,
        callId: String,
    ) {
        mutateConversation(conversationId) { conversation ->
            val recordMessages = conversation.messageNodes
                .flatMap { it.messages }
                .mapNotNull { message ->
                    message.voiceCallRecord()
                        ?.takeIf { it.callId == callId }
                        ?.let { record -> message to record }
                }
            if (recordMessages.isEmpty()) return@mutateConversation conversation

            val linkedMessageIds = buildSet {
                recordMessages.forEach { (message, record) ->
                    addAll(record.messageIds)
                    if (!record.standalone) add(message.id.toString())
                }
            }
            val updatedNodes = conversation.messageNodes.mapNotNull { node ->
                val remainingMessages = node.messages.filterNot { message ->
                    message.id.toString() in linkedMessageIds ||
                        message.voiceCallRecord()?.callId == callId
                }
                if (remainingMessages.isEmpty()) {
                    null
                } else {
                    node.copy(
                        messages = remainingMessages,
                        selectIndex = node.selectIndex.coerceAtMost(remainingMessages.lastIndex),
                    )
                }
            }
            conversation.copy(messageNodes = updatedNodes)
        }
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        mutateMessage(conversationId, messageId) { latest ->
            latest.deleteMessageFromNode(messageId) ?: if (failIfMissing) {
                throw NoSuchElementException("Message not found")
            } else latest
        }
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        launchWithConversationReference(conversationId) {
            updateTranslationField(conversationId, messageId, null)
            persistConversation(conversationId)
        }
    }

    fun clearVoiceCallTranslation(
        conversationId: Uuid,
        messageId: Uuid,
        bubbleKey: String,
        clearLegacyTranslation: Boolean,
    ) {
        launchWithConversationReference(conversationId) {
            updateVoiceCallTranslationField(
                conversationId = conversationId,
                messageId = messageId,
                bubbleKey = bubbleKey,
                translationText = null,
                clearLegacyTranslation = clearLegacyTranslation,
                clearAllTranslations = true,
            )
            persistConversation(conversationId)
        }
    }

    fun clearChatVoiceSegmentTranslation(
        conversationId: Uuid,
        messageId: Uuid,
        segmentIndex: Int,
    ) {
        launchWithConversationReference(conversationId) {
            updateChatVoiceSegmentTranslation(
                conversationId = conversationId,
                messageId = messageId,
                segmentIndex = segmentIndex,
                translationText = null,
            )
            persistConversation(conversationId)
        }
    }

    // 停止当前会话生成任务（不清理会话缓存）
    fun cancelGeneration(conversationId: Uuid): Job? =
        sessions[conversationId]?.getJob()?.also { it.cancel() }

    suspend fun stopGeneration(
        conversationId: Uuid,
        expectedJob: Job? = cancelGeneration(conversationId),
        expectedMessageId: Uuid? = null,
    ) {
        val job = expectedJob ?: return
        val stoppedMessageId = expectedMessageId
            ?: getConversationFlow(conversationId).value.messageNodes.lastOrNull()?.currentMessage?.id
        job.cancel()
        job.join()
        // Cleanup belongs to the cancelled turn, never to a newly submitted user message.
        if (sessions[conversationId]?.getJob()?.let { it !== job } == true) return

        val currentConversation = getConversationFlow(conversationId).value
        val lastNode = currentConversation.messageNodes.lastOrNull() ?: return
        val lastMessage = lastNode.currentMessage
        if (lastMessage.id != stoppedMessageId) return
        mutateConversation(conversationId) { latest ->
            if (sessions[conversationId]?.getJob()?.let { it !== job } == true) return@mutateConversation latest
            val latestNode = latest.messageNodes.lastOrNull() ?: return@mutateConversation latest
            if (latestNode.currentMessage.id != stoppedMessageId) return@mutateConversation latest
            val updated = latestNode.currentMessage.finishPendingTools(::cancelToolByUser)
            latest.copy(messageNodes = latest.messageNodes.dropLast(1) + latestNode.copy(
                messages = latestNode.messages.map { if (it.id == updated.id) updated else it },
            ))
        }
    }
}

private fun List<UIMessagePart>.asMomentPlainText(): String {
    return joinToString("\n") { part ->
        when (part) {
            is UIMessagePart.Text -> part.text
            is UIMessagePart.Image -> "[image]"
            is UIMessagePart.Video -> "[video]"
            is UIMessagePart.Audio -> "[audio]"
            is UIMessagePart.Document -> "[document: ${part.fileName}]"
            is UIMessagePart.Tool -> part.output.asMomentPlainText()
            else -> ""
        }
    }.trim()
}

private fun Long.toMomentTimeLabel(): String {
    return runCatching {
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochMilli(this))
    }.getOrElse {
        toString()
    }
}

private fun List<UIMessage>.sanitizeVoiceCallOutput(): List<UIMessage> {
    return map { message ->
        if (message.role != MessageRole.ASSISTANT) {
            message
        } else {
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Text -> part.copy(text = part.text.sanitizeVoiceCallTextForOutput())
                        is UIMessagePart.Reasoning -> part.copy(reasoning = part.reasoning.sanitizeVoiceCallTextForOutput())
                        else -> part
                    }
                }
            )
        }
    }
}

internal fun UIMessage.forConversationCompression(
    isVoiceCallTranscript: Boolean,
): UIMessage {
    if (!isVoiceCallTranscript) return this

    val markedTranscript = buildString {
        appendLine("[VOICE_CALL_TRANSCRIPT_SEGMENT]")
        appendLine("This text is from a voice call, not a normal chat message.")
        appendLine(toText())
        append("[/VOICE_CALL_TRANSCRIPT_SEGMENT]")
    }
    return copy(
        parts = listOf(UIMessagePart.Text(markedTranscript)),
    )
}

internal fun effectiveCompressionKeepRecentMessages(keepRecentMessages: Int): Int {
    return keepRecentMessages.coerceAtLeast(1)
}

internal fun estimateCompressionTokens(text: String): Int {
    var asciiChars = 0
    var nonAsciiChars = 0
    text.forEach { char ->
        if (char.code <= 0x7F) {
            asciiChars++
        } else {
            nonAsciiChars++
        }
    }
    return ((asciiChars + 3) / 4 + nonAsciiChars).coerceAtLeast(1)
}
