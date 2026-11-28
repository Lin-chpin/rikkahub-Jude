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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.isEmptyInputMessage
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
import me.rerere.rikkahub.data.ai.GenerationHandler
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.prompts.buildVoiceCallAudioTagPrompt
import me.rerere.rikkahub.data.ai.prompts.buildVoiceCallAudioTaggingRequest
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.REQUEST_VOICE_CALL_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.chatInputTransformers
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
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
import me.rerere.rikkahub.data.files.copyWithForkedFiles
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.voice.VOICE_CALL_UNAVAILABLE_MESSAGE
import me.rerere.rikkahub.data.voice.ChatVoiceReplyMaterializer
import me.rerere.rikkahub.data.voice.inspectChatVoiceReplyMaterialization
import me.rerere.rikkahub.data.voice.toDiagnosticDetails
import me.rerere.rikkahub.data.voice.chatVoiceReply
import me.rerere.rikkahub.data.voice.withEditedChatVoiceReplyText
import me.rerere.rikkahub.data.voice.updateChatVoiceReplySegment
import me.rerere.rikkahub.data.voice.VoiceCallCompletion
import me.rerere.rikkahub.data.voice.VoiceCallVisualSendStatus
import me.rerere.rikkahub.data.voice.isStandaloneVoiceCallRecord
import me.rerere.rikkahub.data.voice.voiceCallRecord
import me.rerere.rikkahub.data.voice.voiceCallRecordNodeIdsFullyCoveredBy
import me.rerere.rikkahub.data.voice.standaloneVoiceCallRecord
import me.rerere.rikkahub.data.voice.withStandaloneVoiceCallSummary
import me.rerere.rikkahub.data.voice.voiceCallSummaryPrompt
import me.rerere.rikkahub.data.voice.VoiceCallAudioTagFormat
import me.rerere.rikkahub.data.voice.VoiceCallAudioTagSelectionResult
import me.rerere.rikkahub.data.voice.VoiceCallTaggingFallbackReason
import me.rerere.rikkahub.data.voice.consumePendingVoiceCallEndedEvent
import me.rerere.rikkahub.data.voice.createVoiceCallAudioTagSelectionTool
import me.rerere.rikkahub.data.voice.splitVoiceCallAudioTaggingSegments
import me.rerere.rikkahub.data.voice.selectVoiceCallAudioTaggingSegmentIndexes
import me.rerere.rikkahub.data.voice.parseVoiceCallAudioTagResponse
import me.rerere.rikkahub.data.voice.voiceCallAudioTagFormatOrNull
import me.rerere.rikkahub.data.voice.VoiceCallAudioTagAssignment
import me.rerere.rikkahub.data.voice.VoiceCallSpeechInput
import me.rerere.rikkahub.data.voice.VoiceCallSpeechSource
import me.rerere.rikkahub.data.voice.VoiceCallAudioTagMode
import me.rerere.rikkahub.data.voice.forVoiceCallProvider
import me.rerere.rikkahub.data.voice.VoiceCallTagSelectionSource
import me.rerere.rikkahub.data.voice.withSelectedVoiceCallAudioTagAssignments
import me.rerere.rikkahub.data.voice.voiceCallAudioTagAssignmentsOrEmpty
import me.rerere.rikkahub.data.voice.withIncrementalVoiceCallAudioTagAssignments
import me.rerere.rikkahub.data.voice.withoutVoiceCallAudioTagsForNormalContext
import me.rerere.rikkahub.data.voice.sanitizeVoiceCallTextForTranslation
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.momentScopeId
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.model.personaScopeId
import me.rerere.rikkahub.data.model.MemoryScope
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.toInitialMessageNodes
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.MomentAuthor
import me.rerere.rikkahub.data.repository.MomentEntry
import me.rerere.rikkahub.data.repository.MomentRepository
import me.rerere.rikkahub.data.repository.AnonymousQuestionRepository
import me.rerere.rikkahub.data.repository.AnonymousQuestionEntry
import me.rerere.rikkahub.utils.applyPlaceholders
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
private const val STREAMING_UI_UPDATE_INTERVAL_NANOS = 50_000_000L
private const val MIN_COMPRESSION_CHUNK_TOKENS = 8000
private const val COMPRESSION_CHUNK_TOKENS_PER_TARGET_TOKEN = 8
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

private val VOICE_CALL_ENDED_TOOL_STATUS = """
    Voice-call state: ENDED. The call has been disconnected.
    The call-specific audio-tag policy no longer applies after hangup.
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
)

data class GenerationDoneEvent(
    val conversationId: Uuid,
    val requestMode: ChatRequestMode,
)

enum class ChatErrorSolution {
    CheckTitleModelSettings,
}

private val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )
}

class ChatService(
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
) {
    // 统一会话管理
    private val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
    private val _sessionsVersion = MutableStateFlow(0L)
    private val conversationPersistence = ConversationPersistence(conversationRepo, filesManager, ::getOrCreateSession)
    private val compressionDiagnostics = ConversationCompressionDiagnosticsRecorder()

    // 错误状态
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
    ) {
        if (error is CancellationException) return
        _errors.update {
            it + ChatError(title = title, error = error, conversationId = conversationId, solution = solution)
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

    // 前台状态管理
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> _isForeground.value = true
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

    private fun getOrCreateSession(conversationId: Uuid): ConversationSession {
        return sessions.computeIfAbsent(conversationId) { id ->
            val settings = settingsStore.settingsFlow.value
            ConversationSession(
                id = id,
                initial = Conversation.ofId(
                    id = id,
                    assistantId = settings.getCurrentAssistant().id
                ),
                scope = appScope,
                onIdle = { removeSession(it) }
            ).also {
                _sessionsVersion.value++
                Log.i(TAG, "createSession: $id (total: ${sessions.size + 1})")
            }
        }
    }

    private fun removeSession(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (session.isInUse) {
            Log.d(TAG, "removeSession: skipped $conversationId (still in use)")
            return
        }
        if (sessions.remove(conversationId, session)) {
            session.cleanup()
            _sessionsVersion.value++
            Log.i(TAG, "removeSession: $conversationId (remaining: ${sessions.size})")
        }
    }

    // ---- 引用管理 ----

    fun addConversationReference(conversationId: Uuid) {
        getOrCreateSession(conversationId).acquire()
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessions[conversationId]?.release()
    }

    private fun launchWithConversationReference(
        conversationId: Uuid,
        block: suspend () -> Unit
    ): Job = appScope.launch(Dispatchers.IO) {
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            try {
                session.initializeState {
                    conversationRepo.getConversationById(conversationId) ?: session.state.value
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

    internal fun getVoiceCallSpeechFlow(conversationId: Uuid): StateFlow<VoiceCallSpeechInput> =
        getOrCreateSession(conversationId).voiceCallSpeech.state

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> {
        val session = sessions[conversationId] ?: return flowOf(null)
        return session.generationJob
    }

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        val session = sessions[conversationId] ?: return MutableStateFlow(null)
        return session.processingStatus
    }

    fun getCompressionDiagnosticsFlow(conversationId: Uuid): StateFlow<List<String>> =
        compressionDiagnostics.observe(conversationId)

    fun clearCompressionDiagnostics(conversationId: Uuid) {
        compressionDiagnostics.clear(conversationId)
    }

    fun recordCompressionDiagnosticSnapshot(
        conversationId: Uuid,
        stage: String,
        details: String? = null,
    ) {
        compressionDiagnostics.record(
            conversationId = conversationId,
            stage = stage,
            conversation = getConversationFlow(conversationId).value,
            details = details,
        )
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

    suspend fun initializeConversation(conversationId: Uuid) {
        val session = getOrCreateSession(conversationId)
        val initializedConversation = session.initializeState {
            val conversation = conversationRepo.getConversationById(conversationId)
            if (conversation != null) {
                settingsStore.updateAssistant(conversation.assistantId)
                conversation
            } else {
                // 新建对话, 并添加预设消息
                val currentSettings = settingsStore.settingsFlowRaw.first()
                val assistant = currentSettings.getCurrentAssistant()
                Conversation.ofId(
                    id = conversationId,
                    assistantId = assistant.id,
                    newConversation = true
                ).copy(messageNodes = assistant.toInitialMessageNodes())
            }
        }
        compressionDiagnostics.record(
            conversationId = conversationId,
            stage = "initialize.ready",
            conversation = initializedConversation,
        )
    }
    // ---- 发送消息 ----

    fun sendMessage(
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
    ) {
        if (content.isEmptyInputMessage()) return

        val timing = if (requestMode == ChatRequestMode.VoiceCall && answer) {
            voiceCallInputTiming ?: GenerationTimingTrace("voice_call:$conversationId")
        } else null
        timing?.mark("send_requested")
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()
        previousJob?.cancel()

        val job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            timing?.mark("send_worker_started")
            try {
                previousJob?.join()
                timing?.mark("conversation_initialize_started")
                initializeConversation(conversationId)
                timing?.mark("conversation_initialize_finished")
                timing?.mark("send_state_started")
                val currentConversation = session.state.value
                var notifyEndedEvent = false
                val conversationBeforeSend = currentConversation
                compressionDiagnostics.record(
                    conversationId = conversationId,
                    stage = "send.before",
                    conversation = conversationBeforeSend,
                    details = "answer=$answer requestMode=$requestMode",
                )
                timing?.mark("send_state_finished")
                timing?.mark("send_settings_started")
                val settings = settingsStore.settingsFlow.first()
                val assistant = settings.getAssistantById(conversationBeforeSend.assistantId)
                    ?: settings.getCurrentAssistant()
                timing?.mark("send_settings_finished")
                timing?.mark("user_input_preprocess_started")
                val processedContent = preprocessUserInputParts(content, assistant)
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
                val userMessage = UIMessage(
                    role = MessageRole.USER,
                    parts = processedContent,
                    annotations = voiceCallImageAnnotations,
                )
                timing?.mark("user_message_save_started", userMessage.id.toString())
                try {
                    mutateConversation(conversationId) { latest ->
                        val consumption = if (answer && requestMode == ChatRequestMode.Normal) latest.consumePendingVoiceCallEndedEvent() else null
                        notifyEndedEvent = consumption?.shouldNotifyModel == true
                        val base = consumption?.conversation ?: latest
                        base.copy(messageNodes = base.messageNodes + userMessage.toMessageNode(), updateAt = Instant.now())
                    }
                } catch (error: Exception) {
                    filesManager.deleteChatFiles(voiceCallImageAnnotations.map { it.uri.toUri() })
                    throw error
                }
                onVoiceCallArchiveImagesSaved?.invoke()
                timing?.mark("user_message_save_finished", userMessage.id.toString())
                timing?.mark("user_message_hook_started")
                LocalBuildIntegration.onUserMessageSent(
                    context = context,
                    message = userMessage,
                    assistantId = conversationBeforeSend.assistantId,
                )
                timing?.mark("user_message_hook_finished")
                compressionDiagnostics.record(
                    conversationId = conversationId,
                    stage = "send.saved",
                    conversation = getConversationFlow(conversationId).value,
                )

                // 开始补全
                if (answer) {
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
                        requestMessageParts = requestParts,
                        onVoiceCallVisualSendStatus = onVoiceCallVisualSendStatus,
                    )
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
                timing?.mark(if (e is CancellationException) "send_cancelled" else "send_failed")
                Logging.log(TAG, "sendMessage failed: ${e.safeFailureDiagnostic()}")
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        session.setJob(job)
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
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()
        previousJob?.cancel()

        val job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                previousJob?.join()
                val conversation = session.state.value

                if (message.role == MessageRole.USER) {
                    // 如果是用户消息，则截止到当前消息
                    mutateConversation(conversationId) { latest ->
                        val index = latest.messageNodes.indexOfFirst { it.messages.any { it.id == message.id } }
                        require(index >= 0) { "Message not found" }
                        latest.copy(messageNodes = latest.messageNodes.take(index + 1))
                    }
                    handleMessageComplete(conversationId)
                } else {
                    if (regenerateAssistantMsg) {
                        val node = conversation.getMessageNodeByMessage(message)
                        val nodeIndex = conversation.messageNodes.indexOf(node)
                        handleMessageComplete(conversationId, messageRange = 0..<nodeIndex)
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
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            }
        }

        session.setJob(job)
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
        val session = getOrCreateSession(conversationId)
        val invite = VoiceCallInviteDeadlines.forTool(context, toolCallId)
        val inviteStatus = invite?.effectiveStatus(System.currentTimeMillis())
        val effectiveApproved = approved && (inviteStatus == null || inviteStatus == "pending")
        val effectiveReason = if (approved && !effectiveApproved) {
            if (inviteStatus == "missed") "The voice call was not answered within 30 seconds." else "The voice call invitation is no longer active."
        } else reason
        VoiceCallInviteDeadlines.complete(context, toolCallId, effectiveApproved, effectiveReason)
        val previousJob = session.getJob()
        previousJob?.cancel()

        val job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                previousJob?.join()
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
                                            part is UIMessagePart.Tool && part.toolCallId == toolCallId -> {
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
                if (isVoiceCallTool) {
                    VoiceCallNotifications.cancel(context, conversationId.toString())
                }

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
    }

    fun reportVoiceCallClosed(
        conversationId: Uuid,
        toolCallId: String? = null,
        failureMessage: String? = null,
        voiceCallCompletion: VoiceCallCompletion? = null,
    ): Job {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()
        previousJob?.cancel()

        val job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                previousJob?.join()

                // Audio tags are call-only speech metadata. Preserve the primary text while
                // removing the selected branch's tags before it returns to normal chat.
                mutateConversation(conversationId) { latest ->
                    var conversation = latest.let { current ->
                        current.updateCurrentMessages(
                            current.currentMessages.map(UIMessage::withoutVoiceCallAudioTagsForNormalContext)
                        )
                    }
                    val completedCallMessages = voiceCallCompletion?.let { completion ->
                        conversation.currentMessages.filter { message ->
                            message.id.toString() in completion.messageIds &&
                                (message.role == MessageRole.USER || message.role == MessageRole.ASSISTANT)
                        }
                    }.orEmpty()
                    val hasVoiceCallConversation = completedCallMessages.any { it.toText().isNotBlank() }
                    voiceCallCompletion?.let { completion ->
                        val hasAiContent = completedCallMessages.any { message ->
                            message.role == MessageRole.ASSISTANT && message.toText().isNotBlank()
                        }
                        val hasArchivedImages = completedCallMessages.any { message ->
                            message.annotations.any { it is UIMessageAnnotation.VoiceCallImageAttachment }
                        }
                        if (hasVoiceCallConversation) {
                            val recordNode = UIMessage(
                                role = MessageRole.ASSISTANT,
                                parts = emptyList(),
                                annotations = listOf(
                                    UIMessageAnnotation.VoiceCallRecord(
                                        callId = completion.callId,
                                        durationSeconds = completion.durationSeconds,
                                        cardAnchor = hasAiContent || hasArchivedImages,
                                        standalone = true,
                                        messageIds = completion.messageIds,
                                        audioSegmentsByMessageId = completion.audioSegmentsByMessageId,
                                        pendingEndedEvent = true,
                                    )
                                ),
                            ).toMessageNode()
                            conversation = conversation.copy(
                                messageNodes = conversation.messageNodes + recordNode
                            )
                        }
                    }
                    if (toolCallId != null) {
                        val target = conversation.messageNodes.mapIndexedNotNull { nodeIndex, node ->
                            node.messages.mapIndexedNotNull { messageIndex, message ->
                                messageIndex.takeIf {
                                    message.parts.any { part ->
                                        part is UIMessagePart.Tool &&
                                            part.toolCallId == toolCallId &&
                                            part.toolName == REQUEST_VOICE_CALL_TOOL_NAME
                                    }
                                }?.let { messageIndex -> nodeIndex to messageIndex }
                            }.firstOrNull()
                        }.firstOrNull()

                        if (target != null) {
                            val (targetNodeIndex, targetMessageIndex) = target
                            val result = buildJsonObject {
                                put("success", failureMessage == null)
                                put("status", if (failureMessage == null) "ended" else "failed")
                                put("message", VOICE_CALL_ENDED_TOOL_STATUS)
                                if (failureMessage != null) {
                                    put("error", failureMessage)
                                }
                            }.toString()
                            val updatedNodes = conversation.messageNodes.mapIndexed { nodeIndex, node ->
                                if (nodeIndex != targetNodeIndex) {
                                    node
                                } else {
                                    node.copy(
                                        messages = node.messages.mapIndexed { messageIndex, message ->
                                            if (messageIndex != targetMessageIndex) {
                                                message
                                            } else {
                                                message.copy(
                                                    parts = message.parts.map { part ->
                                                        if (part is UIMessagePart.Tool && part.toolCallId == toolCallId) {
                                                            part.copy(output = listOf(UIMessagePart.Text(result)))
                                                        } else {
                                                            part
                                                        }
                                                    }
                                                )
                                            }
                                        },
                                        selectIndex = targetMessageIndex,
                                    )
                                }
                            }
                            conversation = conversation.copy(messageNodes = updatedNodes)
                        }
                    }
                    conversation
                }
            } catch (e: Exception) {
                addError(e, conversationId, title = context.getString(R.string.error_title_voice_call))
            }
        }
        session.setJob(job)
        return job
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
    ) {
        val timing = requestTiming ?: if (requestMode == ChatRequestMode.VoiceCall) {
            GenerationTimingTrace("voice_call:$conversationId")
        } else null
        val turnTiming = timing.takeIf { BuildConfig.DEBUG }
        timing?.mark("completion_handler_started")
        val settings = settingsStore.settingsFlow.first()
        val initialConversation = getConversationFlow(conversationId).value
        val assistant = settings.getAssistantById(initialConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId) ?: run {
            onVoiceCallVisualSendStatus?.invoke(VoiceCallVisualSendStatus.FAILED)
            return
        }

        val senderName = if (assistant.useAssistantAvatar) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }

        val generationJob = currentCoroutineContext().job
        var speechReply: VoiceCallSpeechSource.Reply? = null
        var visualResponseReported = false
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
            val voiceCallAudioTagFormat = settings.getSelectedTTSProvider()
                ?.voiceCallAudioTagFormatOrNull()
                ?.takeIf {
                    allowVoiceCallAudioTags && requestMode == ChatRequestMode.VoiceCall
                }
            val voiceCallAudioTagMode = settings.voiceCallAudioTagMode.forVoiceCallProvider(
                settings.getSelectedTTSProvider(),
            )

            // start generating
            val session = getOrCreateSession(conversationId)
            // Both modes upload the same history projection; audio directions belong to speech, not cached history.
            val generationMessages = conversation.messagesForGeneration(messageRange)
                .map(UIMessage::withoutVoiceCallAudioTagsForNormalContext)
            val generationBaseMessageIds = conversation.currentMessages.mapTo(mutableSetOf()) { it.id }
            if (requestMode == ChatRequestMode.VoiceCall) {
                speechReply = session.voiceCallSpeech.begin(
                    generationJob = currentCoroutineContext().job,
                    historyMessageIds = generationBaseMessageIds,
                    tagMode = voiceCallAudioTagMode,
                    tagFormat = voiceCallAudioTagFormat,
                    timing = turnTiming,
                )
            }
            val voiceCallToolEnabled = LocalToolOption.VoiceCall in assistant.localTools
            val voiceCallConfigured = settings.getSelectedTTSProvider() != null
            val localToolOptions = assistant.localTools.filterNot {
                it == LocalToolOption.Tts && !voiceCallConfigured
            }
            val ttsVoiceDirectorGuidance = settings.getSelectedTTSProvider()
                ?.voiceCallAudioTagFormatOrNull()
                ?.takeIf {
                    LocalToolOption.Tts in localToolOptions &&
                        (it == VoiceCallAudioTagFormat.ELEVEN_LABS_V3 || it == VoiceCallAudioTagFormat.ELEVEN_LABS_V4)
                }
                ?.let { settings.elevenLabsVoiceDirectorPrompt }
            val proactiveVoiceCallEnabled = voiceCallToolEnabled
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
            val runtimeUserContextPrompt = listOfNotNull(
                voiceCallRuntimePrompt,
                if (requestMode == ChatRequestMode.VoiceCall) listOf(
                    VOICE_CALL_SYSTEM_PROMPT_COMMON.trimIndent(),
                    buildVoiceCallAudioTagPrompt(
                        voiceCallAudioTagMode,
                        voiceCallAudioTagFormat,
                        settings.elevenLabsVoiceDirectorPrompt,
                    ),
                ).joinToString("\n\n") else null,
                buildChatVoiceBarTagTailReminder(
                    requestMode = requestMode,
                    voiceCallRuntimeState = voiceCallRuntimeState,
                    ttsVoiceDirectorGuidance = ttsVoiceDirectorGuidance,
                ),
                momentContextPrompt,
                anonymousQuestionContextPrompt,
            ).joinToString("\n\n").takeIf { it.isNotBlank() }
            val runtimeStateSystemPrompt = listOfNotNull(
                conversation.voiceCallSummaryPrompt(messageRange),
                additionalSystemPrompt,
            ).joinToString("\n\n").takeIf { it.isNotBlank() }
            var voiceCallFailureReported = false
            Log.i("PromptCacheContext", "conversation=$conversationId requestMode=$requestMode runtimeState=$voiceCallRuntimeState " +
                "connectionEvent=${voiceCallUserEventState != null} historyProjection=spoken_text " +
                "runtimePlacement=${if (runtimeUserContextPrompt != null) "last_user" else "none"}")
            val generationFlow = generationHandler.generateText(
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
                    addError(warning, conversationId, title = "图片识别")
                },
                settings = settings,
                model = model,
                processingStatus = session.processingStatus,
                messages = generationMessages,
                startNewAssistantMessage = requestMode == ChatRequestMode.VoiceCall,
                assistant = if (requestMode == ChatRequestMode.VoiceCall &&
                    ((settings.getSelectedTTSProvider() as? TTSProviderSetting.ElevenLabs)?.let {
                        it.fullDuplex && it.isElevenLabsV4Family()
                    } == true || settings.getSelectedTTSProvider() is TTSProviderSetting.FishAudio)
                ) assistant.copy(streamOutput = true) else assistant,
                conversationId = conversation.id,
                requestSource = requestMode.name,
                voiceCallTiming = turnTiming,
                conversationSystemPrompt = conversation.customSystemPrompt,
                conversationContextSummary = conversation.compressedSummary,
                conversationModeInjectionIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                runtimeStateSystemPrompt = runtimeStateSystemPrompt,
                runtimeUserContextPrompt = runtimeUserContextPrompt,
                disabledToolNames = if (voiceCallRuntimeState == VoiceCallRuntimeState.ENDED) {
                    setOf(REQUEST_VOICE_CALL_TOOL_NAME)
                } else emptySet(),
                extraSystemPrompt = listOfNotNull(
                    PROACTIVE_VOICE_CALL_SYSTEM_PROMPT.trimIndent().takeIf { proactiveVoiceCallEnabled },
                    ANONYMOUS_QUESTION_SYSTEM_PROMPT.takeIf {
                        assistant.anonymousQuestionBoxEnabled
                    },
                ).joinToString("\n\n").takeIf { it.isNotBlank() },
                memories = buildList {
                    // 本地记忆工具记录统一属于助手，所有会话都读取同一份记忆。
                    addAll(memoryRepository.getMemories(MemoryScope.assistant(assistant.id)))
                },
                inputTransformers = buildList {
                    addAll(chatInputTransformers)
                    add(templateTransformer)
                },
                outputTransformers = outputTransformers,
                tools = chatToolFactory.createTools(
                    settings = settings,
                    assistant = assistant,
                    model = model,
                    legacyToolNames = conversation.currentMessages.lastOrNull()?.getTools()
                        ?.filterNot { it.isExecuted }?.mapTo(mutableSetOf()) { it.toolName }.orEmpty(),
                    localToolOptions = localToolOptions,
                    usageLockEnabled = settings.usageReminderConfig.lockEnabled,
                    voiceCallConfigured = voiceCallConfigured,
                    momentAssistantId = momentScopeId.takeIf { assistant.momentsEnabled },
                    anonymousQuestionScopeId = anonymousQuestionScopeId.takeIf { assistant.anonymousQuestionBoxEnabled },
                    includeBuildTools = true,
                    buildToolAssistantId = assistant.id,
                    enabledSkills = assistant.enabledSkills,
                    ttsVoiceDirectorGuidance = ttsVoiceDirectorGuidance,
                    voiceCallActive = requestMode == ChatRequestMode.VoiceCall,
                ),
            )
            var latestPrimaryMessages: List<UIMessage>? = null
            val incrementalVoiceCallTagging =
                requestMode == ChatRequestMode.VoiceCall &&
                    voiceCallAudioTagMode == VoiceCallAudioTagMode.SECOND_PASS &&
                    voiceCallAudioTagFormat != null
            val tagAssignmentsByMessageId = mutableMapOf<kotlin.uuid.Uuid, MutableMap<Int, VoiceCallAudioTagAssignment?>>()
            val nextTagIndexByMessageId = mutableMapOf<kotlin.uuid.Uuid, Int>()
            val tagProjectionLock = Any()
            var streamingMessageId: kotlin.uuid.Uuid? = null
            var streamingNodeIndex: Int? = null
            var lastStreamingUiUpdateNanos = 0L
            var voiceCallNotificationSent = false

            coroutineScope {
                val tagJobs = mutableListOf<Job>()
                fun enqueueVoiceCallTagging(messages: List<UIMessage>, includeUnfinishedTail: Boolean) {
                    if (!incrementalVoiceCallTagging) return
                    val primaryReply = speechReply?.currentReply(messages)?.takeIf { it.toText().isNotBlank() }
                        ?: return
                    val segments = splitVoiceCallAudioTaggingSegments(primaryReply.toText().trim())
                    val lastEligibleIndex = if (includeUnfinishedTail) {
                        segments.lastIndex
                    } else {
                        segments.indexOfLast { segment ->
                            segment.lastOrNull() in setOf('。', '.', '！', '!', '？', '?', '；', ';', '\n')
                        }
                    }
                    if (lastEligibleIndex < 0) return
                    val nextIndex = synchronized(tagProjectionLock) {
                        nextTagIndexByMessageId[primaryReply.id] ?: 0
                    }
                    if (nextIndex > lastEligibleIndex) return
                    for (index in nextIndex..lastEligibleIndex) {
                        val sentence = segments.getOrNull(index) ?: continue
                        synchronized(tagProjectionLock) {
                            nextTagIndexByMessageId[primaryReply.id] = index + 1
                        }
                        tagJobs += launch {
                            val assignmentResult = try {
                                Result.success(
                                    tagVoiceCallSentence(
                                        settings = settings,
                                        model = model,
                                        assistant = assistant,
                                        processingStatus = session.processingStatus,
                                        primaryReply = primaryReply,
                                        sentence = sentence,
                                        format = voiceCallAudioTagFormat!!,
                                    )
                                )
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                Result.failure(error)
                            }
                            if (assignmentResult.isFailure) {
                                Logging.log(
                                    TAG,
                                    "sentence voice-call tagging failed; using no-tag fallback: " +
                                        assignmentResult.exceptionOrNull()?.safeFailureDiagnostic(),
                                )
                            }
                            synchronized(tagProjectionLock) {
                                if (!generationJob.isActive || session.getJob() !== generationJob) return@synchronized
                                tagAssignmentsByMessageId
                                    .getOrPut(primaryReply.id) { mutableMapOf() }[index] = assignmentResult.getOrNull()
                                session.updateGenerationState(generationJob) { currentConversation ->
                                    val currentReply = currentConversation.currentMessages
                                        .firstOrNull { it.id == primaryReply.id }
                                    if (currentReply != null) {
                                        val projectedReply = currentReply.withIncrementalVoiceCallAudioTagAssignments(
                                            assignments = tagAssignmentsByMessageId.getValue(primaryReply.id),
                                            format = voiceCallAudioTagFormat,
                                        )
                                        speechReply?.publishTagged(projectedReply)
                                        currentConversation.updateMessageAtNodeIndex(
                                                nodeIndex = currentConversation.messageNodes.indexOfFirst { node ->
                                                    node.messages.any { it.id == projectedReply.id }
                                                }.takeIf { it >= 0 },
                                                message = projectedReply,
                                            )
                                    } else currentConversation
                                }
                            }
                        }
                    }
                }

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
                    val finalStreamMessage = latestPrimaryMessages?.lastOrNull()?.let { message ->
                        synchronized(tagProjectionLock) {
                            tagAssignmentsByMessageId[message.id]?.let { assignments ->
                                message.withIncrementalVoiceCallAudioTagAssignments(
                                    assignments = assignments,
                                    format = voiceCallAudioTagFormat!!,
                                )
                            } ?: message
                        }
                    }
                    session.updateGenerationState(generationJob, allowCancelled = true) { currentConversation ->
                        if (session.getJob() !== generationJob) return@updateGenerationState currentConversation
                        val conversationBeforeFinish = if (finalStreamMessage != null) {
                            val nodeIndex = if (streamingMessageId == finalStreamMessage.id) {
                                streamingNodeIndex
                            } else {
                                currentConversation.visibleMessageNodeIndexAt(
                                    latestPrimaryMessages!!.lastIndex,
                                )
                            }
                            currentConversation.updateMessageAtNodeIndex(
                                nodeIndex = nodeIndex,
                                message = finalStreamMessage,
                            )
                        } else {
                            currentConversation
                        }
                        val updatedConversation = conversationBeforeFinish.copy(
                            messageNodes = conversationBeforeFinish.messageNodes.map { node ->
                                node.copy(messages = node.messages.map { it.finishReasoning() })
                            },
                            updateAt = Instant.now()
                        )
                        updatedConversation
                    }
                    timing?.mark("final_state_published")

                    // Show notification if app is not in foreground
                    if (!isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration) {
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
                            if (!voiceCallNotificationSent && !isForeground.value &&
                                voiceCallRuntimeState == VoiceCallRuntimeState.INACTIVE
                            ) {
                                chunkMessages.asSequence()
                                    .flatMap { it.parts.asSequence() }
                                    .filterIsInstance<UIMessagePart.Tool>()
                                    .firstOrNull {
                                        it.toolName == REQUEST_VOICE_CALL_TOOL_NAME && !it.isExecuted
                                    }
                                    ?.let { tool ->
                                        VoiceCallNotifications.show(
                                            context = context,
                                            conversationId = conversationId.toString(),
                                            senderName = senderName,
                                            reasonPayload = tool.input,
                                            toolCallId = tool.toolCallId,
                                        )
                                        voiceCallNotificationSent = true
                                    }
                            }
                            val projectedMessages = synchronized(tagProjectionLock) {
                                if (!incrementalVoiceCallTagging) {
                                    chunkMessages
                                } else {
                                    chunkMessages.map { message ->
                                        tagAssignmentsByMessageId[message.id]?.let { assignments ->
                                            message.withIncrementalVoiceCallAudioTagAssignments(
                                                assignments = assignments,
                                                format = voiceCallAudioTagFormat!!,
                                            )
                                        } ?: message
                                    }
                                }
                            }
                            synchronized(tagProjectionLock) {
                                speechReply?.publish(projectedMessages)
                                session.updateGenerationState(generationJob) { currentConversation ->
                                    val streamedMessage = projectedMessages.lastOrNull()
                                    val now = System.nanoTime()
                                    val shouldUpdateUi = streamedMessage != null && (
                                        streamingMessageId != streamedMessage.id ||
                                            now - lastStreamingUiUpdateNanos >= STREAMING_UI_UPDATE_INTERVAL_NANOS
                                        )
                                    if (shouldUpdateUi) {
                                        val nodeIndex = if (streamingMessageId == streamedMessage.id) {
                                            streamingNodeIndex
                                        } else {
                                            currentConversation.visibleMessageNodeIndexAt(projectedMessages.lastIndex)
                                        }
                                        val updatedConversation = currentConversation.updateMessageAtNodeIndex(
                                            nodeIndex = nodeIndex,
                                            message = streamedMessage,
                                        )
                                        streamingMessageId = streamedMessage.id
                                        streamingNodeIndex = nodeIndex ?: updatedConversation.messageNodes.lastIndex
                                        lastStreamingUiUpdateNanos = now
                                        timing?.firstText("text_state_published", streamedMessage)
                                        updatedConversation
                                    } else currentConversation
                                }
                            }
                            enqueueVoiceCallTagging(chunkMessages, includeUnfinishedTail = false)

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

                if (incrementalVoiceCallTagging) {
                    enqueueVoiceCallTagging(
                        getConversationFlow(conversationId).value.currentMessages,
                        includeUnfinishedTail = true,
                    )
                }
                tagJobs.forEach { it.join() }
                if (incrementalVoiceCallTagging) {
                    synchronized(tagProjectionLock) {
                        session.updateGenerationState(generationJob) { currentConversation ->
                            val projectedMessages = currentConversation.currentMessages.map { message ->
                                tagAssignmentsByMessageId[message.id]?.let { assignments ->
                                    message.withIncrementalVoiceCallAudioTagAssignments(
                                        assignments = assignments,
                                        format = voiceCallAudioTagFormat!!,
                                    )
                                } ?: message
                            }
                            currentConversation.updateCurrentMessages(projectedMessages)
                        }
                    }
                }
            }

            if (!incrementalVoiceCallTagging && voiceCallAudioTagMode == VoiceCallAudioTagMode.SECOND_PASS && voiceCallAudioTagFormat != null) {
                val primaryMessages = latestPrimaryMessages
                    ?: getConversationFlow(conversationId).value.currentMessages
                val taggedMessages = applySecondPassVoiceCallAudioTags(
                    settings = settings,
                    model = model,
                    assistant = assistant,
                    processingStatus = session.processingStatus,
                    primaryMessages = primaryMessages,
                    format = voiceCallAudioTagFormat,
                )
                session.updateGenerationState(generationJob) { it.updateCurrentMessages(taggedMessages) }
            }

            if (requestMode == ChatRequestMode.Normal) {
                compressionDiagnostics.record(
                    conversationId = conversationId,
                    stage = "voice_reply.materialize.before",
                    conversation = getConversationFlow(conversationId).value,
                    details = "generationBaseMessages=${generationBaseMessageIds.size}",
                )
                val materializationInspection = inspectChatVoiceReplyMaterialization(
                    conversation = getConversationFlow(conversationId).value,
                    generationBaseMessageIds = generationBaseMessageIds,
                )
                compressionDiagnostics.record(
                    conversationId = conversationId,
                    stage = "voice_reply.materialize.target",
                    conversation = getConversationFlow(conversationId).value,
                    details = materializationInspection.toDiagnosticDetails(),
                )
                try {
                    val materializationBase = getConversationFlow(conversationId).value
                    chatVoiceReplyMaterializer.materialize(
                        conversation = materializationBase,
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
                        compressionDiagnostics.record(
                            conversationId = conversationId,
                            stage = "voice_reply.materialize.exception",
                            conversation = getConversationFlow(conversationId).value,
                            details = "type=${error.javaClass.simpleName}",
                        )
                    }
                    throw error
                }
                compressionDiagnostics.record(
                    conversationId = conversationId,
                    stage = "voice_reply.materialize.after",
                    conversation = getConversationFlow(conversationId).value,
                )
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
                        Logging.log(TAG, "handleMessageComplete: generation persistence also failed type=${persistError::class.simpleName}")
                    }
            }

            if (it is CancellationException) {
                return@onFailure
            }

            addError(it, conversationId, title = context.getString(R.string.error_title_generation))
            Logging.log(TAG, "handleMessageComplete failed: ${it.safeFailureDiagnostic()}")
        }.onSuccess {
            if (getOrCreateSession(conversationId).getJob() !== generationJob) {
                onVoiceCallVisualSendStatus?.invoke(VoiceCallVisualSendStatus.CANCELLED)
                return@onSuccess
            }
            onVoiceCallVisualSendStatus?.invoke(VoiceCallVisualSendStatus.COMPLETED)
            val finalConversation = getConversationFlow(conversationId).value
            speechReply?.publish(finalConversation.currentMessages)
            speechReply?.finish()
            timing?.mark("speech_input_finished")
            timing?.mark("conversation_save_started")
            persistConversation(conversationId)
            timing?.mark("conversation_save_finished")

            finalConversation.currentMessages
                .lastOrNull { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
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

    private suspend fun tagVoiceCallSentence(
        settings: Settings,
        model: Model,
        assistant: Assistant,
        processingStatus: MutableStateFlow<String?>,
        primaryReply: UIMessage,
        sentence: String,
        format: VoiceCallAudioTagFormat,
    ): VoiceCallAudioTagAssignment? {
        val sentenceMessage = primaryReply.copy(
            parts = listOf(UIMessagePart.Text(sentence)),
        )
        val taggedMessage = applySecondPassVoiceCallAudioTags(
            settings = settings,
            model = model,
            assistant = assistant,
            processingStatus = processingStatus,
            primaryMessages = listOf(sentenceMessage),
            format = format,
        ).firstOrNull()
        return taggedMessage?.voiceCallAudioTagAssignmentsOrEmpty()?.firstOrNull()
    }

    private suspend fun applySecondPassVoiceCallAudioTags(
        settings: Settings,
        model: Model,
        assistant: Assistant,
        processingStatus: MutableStateFlow<String?>,
        primaryMessages: List<UIMessage>,
        format: VoiceCallAudioTagFormat,
    ): List<UIMessage> {
        val primaryReplyIndex = primaryMessages.indexOfLast { message ->
            message.role == MessageRole.ASSISTANT && message.toText().isNotBlank()
        }
        if (primaryReplyIndex < 0) return primaryMessages

        val primaryReply = primaryMessages[primaryReplyIndex]
        val primaryReplyText = primaryReply.toText().trim()
        val originalSegments = splitVoiceCallAudioTaggingSegments(primaryReplyText)
        val taggingSegmentIndexes = selectVoiceCallAudioTaggingSegmentIndexes(
            segments = originalSegments,
            englishOnly = settings.displaySetting.ttsEnglishOnly,
        )
        if (taggingSegmentIndexes.isEmpty()) return primaryMessages
        val taggingSegments = taggingSegmentIndexes.map(originalSegments::get)
        val filteredTaggingSegmentIndexes = taggingSegmentIndexes
            .takeIf { settings.displaySetting.ttsEnglishOnly }
        val taggingContext = listOf(
            UIMessage.user(
                buildVoiceCallAudioTaggingRequest(taggingSegments)
            )
        )
        val taggingAssistant = assistant.copy(
            systemPrompt = "",
            temperature = 0f,
            topP = 1f,
            contextMessageSize = 1,
            streamOutput = false,
            enableMemory = false,
            useGlobalMemory = false,
            enableRecentChatsReference = false,
            reasoningLevel = ReasoningLevel.OFF,
            localTools = emptyList(),
            modeInjectionIds = emptySet(),
            lorebookIds = emptySet(),
            enabledSkills = emptySet(),
            enableTimeReminder = false,
            allowConversationSystemPrompt = false,
            allowConversationPromptInjection = false,
        )
        val voiceCallAudioTagConfig = settings.voiceCallAudioTagConfig
        val voiceCallAudioTagProviderOverride = if (voiceCallAudioTagConfig.enabled) {
            ProviderSetting.OpenAI(
                apiKey = voiceCallAudioTagConfig.apiKey,
                baseUrl = voiceCallAudioTagConfig.baseUrl,
                chatCompletionsPath = voiceCallAudioTagConfig.chatCompletionsPath,
                useResponseApi = voiceCallAudioTagConfig.useResponseApi,
            )
        } else {
            null
        }
        val voiceCallAudioTagModel = if (
            voiceCallAudioTagConfig.enabled &&
            voiceCallAudioTagConfig.modelId.isNotBlank()
        ) {
            val trimmedModelId = voiceCallAudioTagConfig.modelId.trim()
            Model(
                modelId = trimmedModelId,
                displayName = trimmedModelId,
                type = ModelType.CHAT,
            )
        } else {
            settings.voiceCallAudioTagModelId?.let(settings::findModelById) ?: model
        }
        // 二次标注只依赖本地的 select_voice_call_audio_tags 工具。模型注册表按 id 匹配能力，
        // 常见写法（Qwen3-14B / Qwen-2.5-14B-instruct）匹配不到 TOOL，各 provider 就不会把
        // tools 发出去，模型只能回文本导致 missing_tool_call 回退。这里强制带上 TOOL 能力。
        val voiceCallAudioTaggingModel = voiceCallAudioTagModel.copy(
            abilities = (voiceCallAudioTagModel.abilities + ModelAbility.TOOL).distinct()
        )
        var toolCallCount = 0
        var selectionResult: VoiceCallAudioTagSelectionResult? = null
        val tagSelectionTool = createVoiceCallAudioTagSelectionTool(
            segmentCount = taggingSegments.size,
            format = format,
            onResult = { result ->
                toolCallCount++
                selectionResult = if (toolCallCount == 1) {
                    result
                } else {
                    VoiceCallAudioTagSelectionResult.InvalidArguments
                }
            },
        )
        var requestFailureReason: VoiceCallTaggingFallbackReason? = null
        var rawTaggingResponse = ""
        Logging.log(
            TAG,
            "applySecondPassVoiceCallAudioTags: provider=${format.providerName}, " +
                "segments=${taggingSegments.size}",
        )
        try {
            generationHandler.generateText(
                settings = settings,
                model = voiceCallAudioTaggingModel,
                processingStatus = processingStatus,
                messages = taggingContext,
                assistant = taggingAssistant,
                memories = emptyList(),
                includeMemoriesInPrompt = false,
                tools = listOf(tagSelectionTool),
                maxSteps = 1,
                extraSystemPrompt = buildVoiceCallAudioTagPrompt(format),
                maxTokensOverride = 2048,
                providerOverride = voiceCallAudioTagProviderOverride,
            ).collect { chunk ->
                if (chunk is GenerationChunk.Messages) {
                    rawTaggingResponse = chunk.messages.lastOrNull()?.toText().orEmpty()
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            requestFailureReason = VoiceCallTaggingFallbackReason.REQUEST_ERROR
            Logging.log(TAG, "applySecondPassVoiceCallAudioTags: ${error.safeFailureDiagnostic()}")
        }
        if (requestFailureReason == null) {
            requestFailureReason = when (selectionResult) {
                null -> VoiceCallTaggingFallbackReason.MISSING_TOOL_CALL
                VoiceCallAudioTagSelectionResult.InvalidArguments ->
                    VoiceCallTaggingFallbackReason.INVALID_TOOL_ARGUMENTS

                is VoiceCallAudioTagSelectionResult.Selected -> null
            }
        }
        Logging.log(
            TAG,
            "applySecondPassVoiceCallAudioTags: completed toolCalls=$toolCallCount, " +
                "selection=${selectionResult?.javaClass?.simpleName ?: "missing"}, " +
                "failure=${requestFailureReason?.displayName ?: "none"}",
        )

        val selectedAssignments = (selectionResult as? VoiceCallAudioTagSelectionResult.Selected)?.assignments
        // 部分模型不调用工具、直接回 JSON 文本：客户端只取校验过的 tagId，按索引映射回自己的
        // 原文分段来渲染，绝不使用模型回填的正文，避免模型改写文本进入语音副本。
        val parsedTextFallbackAssignments = if (selectedAssignments == null && rawTaggingResponse.isNotBlank()) {
            parseVoiceCallAudioTagResponse(rawTaggingResponse, format)
                .takeIf { parsed ->
                    parsed.segments.isNotEmpty() &&
                        parsed.segments.all { it.selectionSource != VoiceCallTagSelectionSource.FALLBACK }
                }
                ?.segments
                ?.map { segment ->
                    VoiceCallAudioTagAssignment(
                        tagId = segment.tag?.id,
                        replacementText = segment.replacementText,
                    )
                }
                ?.takeIf { it.size == taggingSegments.size }
        } else {
            null
        }
        return primaryMessages.mapIndexed { index, message ->
            if (index == primaryReplyIndex) {
                when {
                    selectedAssignments != null -> message.withSelectedVoiceCallAudioTagAssignments(
                        selectedAssignments = selectedAssignments,
                        taggingSegmentIndexes = filteredTaggingSegmentIndexes,
                        format = format,
                        selectionFailureReason = requestFailureReason,
                    )

                    parsedTextFallbackAssignments != null -> message.withSelectedVoiceCallAudioTagAssignments(
                        selectedAssignments = parsedTextFallbackAssignments,
                        taggingSegmentIndexes = filteredTaggingSegmentIndexes,
                        format = format,
                        selectionFailureReason = null,
                    )

                    else -> message.withSelectedVoiceCallAudioTagAssignments(
                        selectedAssignments = null,
                        taggingSegmentIndexes = filteredTaggingSegmentIndexes,
                        format = format,
                        selectionFailureReason = requestFailureReason,
                    )
                }
            } else {
                message
            }
        }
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

    private fun checkInvalidMessages(conversationId: Uuid) {
        updateConversationState(conversationId) { conversation ->
            var messagesNodes = conversation.messageNodes

            // 移除无效 tool (未执行的 Tool)
            messagesNodes = messagesNodes.mapIndexed { _, node ->
                // Check for Tool type with non-executed tools
                val hasPendingTools = node.currentMessage.getTools().any { !it.isExecuted }

                if (hasPendingTools) {
                    // Keep messages that are ready to resume, such as approved/denied/answered tools.
                    val hasResumableTool = node.currentMessage.getTools().any {
                        !it.isExecuted && it.approvalState.canResumeToolExecution()
                    }
                    if (hasResumableTool) {
                        return@mapIndexed node
                    }

                    // If all tools are executed, it's valid
                    val allToolsExecuted = node.currentMessage.getTools().all { it.isExecuted }
                    if (allToolsExecuted && node.currentMessage.getTools().isNotEmpty()) {
                        return@mapIndexed node
                    }

                    // Remove messages that still have unresolved tool approvals.
                    return@mapIndexed node.copy(
                        messages = node.messages.filter { it.id != node.currentMessage.id },
                        selectIndex = node.selectIndex - 1
                    )
                }
                node
            }

            // 更新index
            messagesNodes = messagesNodes.map { node ->
                if (node.messages.isNotEmpty() && node.selectIndex !in node.messages.indices) {
                    node.copy(selectIndex = 0)
                } else {
                    node
                }
            }

            // 移除无效消息
            messagesNodes = messagesNodes.filter { it.messages.isNotEmpty() }

            conversation.copy(messageNodes = messagesNodes)
        }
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
                            "content" to conversation.currentMessages
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText() })
                    ),
                ),
                params = TextGenerationParams(
                    model = model,
                    reasoningLevel = ReasoningLevel.OFF,
                ),
            )

            // 生成完，conversation可能不是最新了，因此需要重新获取
            updateStoredConversation(conversationId) { current ->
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
                            "content" to conversation.currentMessages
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

            updateStoredConversation(conversationId) { current ->
                current.copy(chatSuggestions = suggestions.take(10))
            }
        }.onFailure {
            Logging.log(TAG, "generateChatSuggestions failed: ${it.safeFailureDiagnostic()}")
        }
    }

    // ---- 压缩对话历史 ----

    suspend fun compressVoiceCallRecord(
        conversationId: Uuid,
        callId: String,
    ): Result<Unit> = runCatching {
        val settings = settingsStore.settingsFlow.first()
        initializeConversation(conversationId)
        val base = getConversationFlow(conversationId).value
        val record = base.standaloneVoiceCallRecord(callId)
            ?: throw IllegalStateException("通话记录不存在或不可压缩")
        if (!record.summary.isNullOrBlank()) return@runCatching

        val messageIds = record.messageIds
        val callMessages = base.currentMessages.filter { message ->
            message.id.toString() in messageIds &&
                (message.role == MessageRole.USER || message.role == MessageRole.ASSISTANT)
        }
        if (callMessages.isEmpty()) throw IllegalStateException("通话记录没有可压缩的对话内容")

        val summary = providerManager.generateVoiceCallSummary(settings, callMessages)
        var saved = false
        mutateConversation(conversationId) { current ->
            val latestRecord = current.standaloneVoiceCallRecord(callId)
            if (latestRecord == null || !latestRecord.summary.isNullOrBlank()) {
                current
            } else {
                current.withStandaloneVoiceCallSummary(callId, summary)?.also { saved = true } ?: current
            }
        }
        if (!saved) throw IllegalStateException("通话记录已变化，摘要未保存")
    }

    suspend fun compressConversation(
        conversationId: Uuid,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32,
        autoCompressConfig: AutoCompressConfig? = null,
        compressVisibleNodes: Boolean = true,
    ): Result<Unit> = runCatching {
        val settings = settingsStore.settingsFlow.first()
        initializeConversation(conversationId)
        val compressionBase = getConversationFlow(conversationId).value.normalizeCompressionState()
        val expectedSummary = compressionBase.compressedSummary
        val expectedCompressedNodeIds = compressionBase.activeCompressedMessageNodeIds
        val recoveringMissingSummary = expectedSummary.isNullOrBlank() &&
            expectedCompressedNodeIds.isNotEmpty()
        compressionDiagnostics.record(
            conversationId = conversationId,
            stage = "compress.start",
            conversation = compressionBase,
            details = "targetTokens=$targetTokens keepRecent=$keepRecentMessages",
        )
        val textGenerator = CompressionTextGenerator(providerManager, settings)

        val visibleNodes = compressionBase.visibleMessageNodes
        val voiceCallMessageIds = compressionBase.messageNodes
            .filter { it.currentMessage.isStandaloneVoiceCallRecord() }
            .flatMapTo(mutableSetOf()) { node ->
                node.currentMessage.voiceCallRecord()?.messageIds.orEmpty()
            }
        val summarizedVoiceCallMessageIds = compressionBase.messageNodes
            .filter { it.currentMessage.isStandaloneVoiceCallRecord() }
            .mapNotNull { it.currentMessage.voiceCallRecord() }
            .filter { !it.summary.isNullOrBlank() }
            .flatMapTo(mutableSetOf()) { it.messageIds }
        val allNodes = visibleNodes.filterNot { it.currentMessage.isStandaloneVoiceCallRecord() }
            .filterNot { it.currentMessage.id.toString() in summarizedVoiceCallMessageIds }
        val allMessages = allNodes.map { it.currentMessage }
        if (allMessages.isEmpty() && !recoveringMissingSummary) {
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        }
        val effectiveKeepRecentMessages = effectiveCompressionKeepRecentMessages(keepRecentMessages)

        // Split messages into those to compress and those to keep
        val nodesToCompress = compressionBase.compressionCandidates(
            visibleCandidates = allNodes,
            keepRecentMessages = effectiveKeepRecentMessages,
            includeVisibleCandidates = compressVisibleNodes,
        ).filter { node ->
            !node.currentMessage.isStandaloneVoiceCallRecord() &&
                node.currentMessage.id.toString() !in summarizedVoiceCallMessageIds
        }
        if (nodesToCompress.isEmpty()) {
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        }
        val messagesToCompress = nodesToCompress.map { node ->
            node.currentMessage.forConversationCompression(
                isVoiceCallTranscript = node.currentMessage.id.toString() in voiceCallMessageIds,
            )
        }

        suspend fun generateCompressedSummary(contentToCompress: String, extraContext: String): String {
            return textGenerator.generate(
                content = contentToCompress,
                targetTokens = targetTokens,
                additionalContext = extraContext,
            )
                ?: throw IllegalStateException("Failed to generate compressed summary")
        }

        suspend fun mergeSummaries(summaries: List<String>, extraContext: String): String {
            val nonBlankSummaries = summaries.map { it.trim() }.filter { it.isNotBlank() }
            if (nonBlankSummaries.size <= 1) return nonBlankSummaries.singleOrNull().orEmpty()

            val mergedSummaries = splitTextsForCompression(nonBlankSummaries, targetTokens)
                .map { chunk ->
                    val contentToMerge = chunk.mapIndexed { index, summary ->
                        "Partial summary ${index + 1}:\n$summary"
                    }.joinToString("\n\n")
                    generateCompressedSummary(
                        contentToCompress = contentToMerge,
                        extraContext = extraContext
                    )
                }

            return if (mergedSummaries.size == nonBlankSummaries.size) {
                mergedSummaries.joinToString("\n\n")
            } else {
                mergeSummaries(mergedSummaries, extraContext)
            }
        }

        suspend fun compressMessages(messages: List<UIMessage>): String {
            val contentToCompress = messages.joinToString("\n\n") { it.summaryAsText() }
            val extraContext = buildString {
                append("Summarize only the new messages below.")
                if (additionalPrompt.isNotBlank()) {
                    appendLine()
                    append("Additional instructions from user: $additionalPrompt")
                }
            }
            return generateCompressedSummary(contentToCompress, extraContext)
        }

        // 压缩请求体大、耗时长，限制并发，避免网关同时掐断多个连接。
        val compressionSemaphore = Semaphore(2)
        val compressedSummaries = coroutineScope {
            splitMessagesForCompression(messagesToCompress, targetTokens)
                .map { chunk -> async { compressionSemaphore.withPermit { compressMessages(chunk) } } }
                .awaitAll()
        }

        val compressedSummary = mergeSummaries(
            summaries = compressedSummaries,
            extraContext = buildString {
                append("Merge these partial summaries into one coherent current conversation summary. ")
                append("Remove duplicate headings and duplicate facts, preserve important decisions, ")
                append("user preferences, constraints, open tasks, and current state.")
                if (additionalPrompt.isNotBlank()) {
                    appendLine()
                    append("Additional instructions from user: $additionalPrompt")
                }
            }
        )
        val previousSummary = expectedSummary?.takeIf { it.isNotBlank() }
        val summaryForPrompt = if (previousSummary == null) {
            compressedSummary.ifBlank { null }
        } else {
            val rollingSummaryInput = buildString {
                appendLine("Existing rolling summary:")
                appendLine(previousSummary)
                appendLine()
                appendLine("New summary to merge:")
                appendLine(compressedSummary)
            }
            generateCompressedSummary(
                contentToCompress = rollingSummaryInput,
                extraContext = buildString {
                    append("Merge the existing rolling summary and the new summary into one current conversation summary. ")
                    append("Remove duplicate facts, preserve important decisions, user preferences, constraints, open tasks, and current state. ")
                    append("Mark superseded or corrected information as outdated only when it matters.")
                    if (additionalPrompt.isNotBlank()) {
                        appendLine()
                        append("Additional instructions from user: $additionalPrompt")
                    }
                }
            ).ifBlank { null }
        }
        val selectedNodeIds = nodesToCompress.mapTo(mutableSetOf()) { it.id }
        val coveredNodeIds = expectedCompressedNodeIds + selectedNodeIds
        val voiceCallRecordNodeIdsToCompress =
            compressionBase.voiceCallRecordNodeIdsFullyCoveredBy(coveredNodeIds)
        val nodeIdsToCompress = selectedNodeIds + voiceCallRecordNodeIdsToCompress
        var accepted = false
        mutateConversation(conversationId) { latest ->
            latest.withCompressionResultIfBaseUnchanged(
                expectedSummary = expectedSummary,
                expectedCompressedNodeIds = expectedCompressedNodeIds,
                newSummary = summaryForPrompt,
                nodeIdsToCompress = nodeIdsToCompress,
                newAutoCompressConfig = autoCompressConfig?.copy(keepRecentMessages = effectiveKeepRecentMessages),
            )?.copy(chatSuggestions = emptyList())?.also { accepted = true } ?: latest
        }
        if (!accepted) {
            compressionDiagnostics.record(conversationId, "compress.rejected", getConversationFlow(conversationId).value)
            return@runCatching
        }
        compressionDiagnostics.record(
            conversationId = conversationId,
            stage = "compress.saved",
            conversation = getConversationFlow(conversationId).value,
        )
    }

    private suspend fun autoCompressConversationIfNeeded(
        conversationId: Uuid,
        conversation: Conversation,
    ) {
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
        val config = if (assistant.allowConversationSystemPrompt) {
            conversation.autoCompressConfig
        } else {
            assistant.autoCompressConfig
        } ?: return
        val needsSummaryRecovery = conversation.compressedSummary.isNullOrBlank() &&
            conversation.activeCompressedMessageNodeIds.isNotEmpty()
        if (!config.enabled && !needsSummaryRecovery) return

        val triggerMessageCount = assistant.contextMessageSize
        if (!needsSummaryRecovery && triggerMessageCount <= 0) return

        val keepRecentMessages = config.keepRecentMessages.coerceAtLeast(1)
        if (!needsSummaryRecovery &&
            conversation.visibleMessageNodes.size < keepRecentMessages + triggerMessageCount
        ) return

        compressConversation(
            conversationId = conversationId,
            additionalPrompt = config.additionalPrompt,
            targetTokens = config.targetTokens,
            keepRecentMessages = keepRecentMessages,
            autoCompressConfig = if (assistant.allowConversationSystemPrompt) {
                config.copy(keepRecentMessages = keepRecentMessages)
            } else {
                null
            },
            compressVisibleNodes = config.enabled,
        ).onFailure {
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

    suspend fun mutateConversation(conversationId: Uuid, update: (Conversation) -> Conversation): Conversation =
        conversationPersistence.mutateConversation(conversationId, update)

    suspend fun persistConversation(conversationId: Uuid) = conversationPersistence.persistConversation(conversationId)

    private suspend fun updateStoredConversation(conversationId: Uuid, update: (Conversation) -> Conversation) =
        conversationPersistence.updateStoredConversation(conversationId, update)

    suspend fun appendExternalMessage(
        conversationId: Uuid,
        assistant: Assistant,
        message: UIMessage,
        createIfMissing: Boolean = false,
        canAppend: suspend () -> Boolean,
    ): Boolean = conversationPersistence.appendExternalMessage(conversationId, assistant, message, createIfMissing, canAppend)

    suspend fun deleteConversation(conversation: Conversation, deleteFiles: Boolean = true): Conversation {
        stopGeneration(conversation.id)
        return conversationPersistence.deleteConversation(conversation, deleteFiles)
    }

    suspend fun restoreConversation(conversation: Conversation) = conversationPersistence.restoreConversation(conversation)

    suspend fun finishConversationDeletion(conversation: Conversation) = conversationPersistence.finishConversationDeletion(conversation)

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        launchWithConversationReference(conversationId) {
            try {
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
                    return@launchWithConversationReference
                }

                val sourceMessage = currentMessage ?: message
                val messageText = sourceMessage.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()

                if (messageText.isBlank()) return@launchWithConversationReference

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
            } catch (e: Exception) {
                // Clear translation field on error
                clearTranslationField(conversationId, message.id)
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
                val settings = settingsStore.settingsFlow.first()
                val loadingText = context.getString(R.string.translating)
                val currentMessage = getConversationFlow(conversationId).value.messageNodes
                    .asSequence()
                    .flatMap { it.messages.asSequence() }
                    .firstOrNull { it.id == message.id }
                val cachedTranslation = currentMessage?.voiceCallTranslations?.get(bubbleKey)
                if (cachedTranslation?.isNotBlank() == true) {
                    return@launchWithConversationReference
                }
                if (sourceText.isBlank()) return@launchWithConversationReference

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
            } catch (e: Exception) {
                updateVoiceCallTranslationField(
                    conversationId = conversationId,
                    messageId = message.id,
                    bubbleKey = bubbleKey,
                    translationText = null,
                )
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
                    return@launchWithConversationReference
                }
                if (sourceText.isBlank()) return@launchWithConversationReference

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
            } catch (e: Exception) {
                updateChatVoiceSegmentTranslation(
                    conversationId = conversationId,
                    messageId = message.id,
                    segmentIndex = segmentIndex,
                    translationText = null,
                )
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
                                    segment.copy(translation = translationText?.takeIf { it.isNotBlank() })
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
        parts: List<UIMessagePart>
    ) {
        if (parts.isEmptyInputMessage()) return

        val currentConversation = getConversationFlow(conversationId).value
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(currentConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val processedParts = preprocessUserInputParts(parts, assistant)
        mutateConversation(conversationId) { latest ->
            val updatedNodes = latest.messageNodes.map { node ->
                if (!node.messages.any { it.id == messageId }) {
                    return@map node
                }
                val original = node.messages.first { it.id == messageId }
                val editedMessage = if (original.chatVoiceReply() != null) {
                    original.withEditedChatVoiceReplyText(processedParts).copy(id = Uuid.random())
                } else UIMessage(role = node.role, parts = processedParts)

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
        val currentConversation = getConversationFlow(conversationId).value
        val targetNodeIndex = currentConversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            throw NoSuchElementException("Message not found")
        }
        compressionDiagnostics.record(
            conversationId = conversationId,
            stage = "fork.before",
            conversation = currentConversation,
            details = "targetIndex=" + targetNodeIndex,
        )

        val copiedFiles = mutableMapOf<String, String>()
        fun copyForkFile(url: String): String {
            if (!url.startsWith("file:")) return url
            return copiedFiles.getOrPut(url) {
                requireNotNull(filesManager.createChatFilesByContents(listOf(url.toUri())).singleOrNull()) {
                    "Cannot copy attachment for the new conversation"
                }.toString()
            }
        }
        val copiedNodePairs = try {
            currentConversation.messageNodes
            .subList(0, targetNodeIndex + 1)
            .map { sourceNode ->
                sourceNode.id to sourceNode.copy(
                    id = Uuid.random(),
                    messages = sourceNode.messages.map { message ->
                        message.copyWithForkedFiles(::copyForkFile)
                    }
                )
            }
        } catch (error: Throwable) {
            filesManager.deleteChatFiles(copiedFiles.values.map { it.toUri() })
            throw error
        }
        val copiedNodeIdsBySourceId = copiedNodePairs.associate { (sourceNodeId, copiedNode) ->
            sourceNodeId to copiedNode.id
        }
        val copiedNodes = copiedNodePairs.map { it.second }
        val targetNodeId = currentConversation.messageNodes[targetNodeIndex].id
        val forkCompressionState = currentConversation.compressionStateForFork(
            targetNodeId = targetNodeId,
            copiedNodeIdsBySourceId = copiedNodeIdsBySourceId,
        )

        val forkConversation = Conversation(
            id = Uuid.random(),
            assistantId = currentConversation.assistantId,
            messageNodes = copiedNodes,
            customSystemPrompt = currentConversation.customSystemPrompt,
            modeInjectionIds = currentConversation.modeInjectionIds,
            lorebookIds = currentConversation.lorebookIds,
            compressedSummary = forkCompressionState.summary,
            compressedMessageNodeIds = forkCompressionState.compressedNodeIds,
            autoCompressConfig = currentConversation.autoCompressConfig,
        )

        mutateConversation(forkConversation.id) { forkConversation }
        compressionDiagnostics.record(
            conversationId = conversationId,
            stage = "fork.completed",
            conversation = currentConversation,
            details = "forkId=" + forkConversation.id +
                " copiedNodes=" + copiedNodes.size +
                " mappedCompressed=" + forkCompressionState.compressedNodeIds.size,
        )
        compressionDiagnostics.record(
            conversationId = forkConversation.id,
            stage = "fork.created",
            conversation = forkConversation,
            details = "sourceId=" + conversationId + " targetIndex=" + targetNodeIndex,
        )
        return forkConversation
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        mutateConversation(conversationId) { currentConversation ->
            val targetNode = currentConversation.messageNodes.firstOrNull { it.id == nodeId }
                ?: throw NoSuchElementException("Message node not found")

            if (selectIndex !in targetNode.messages.indices) {
                throw IllegalArgumentException("Invalid selectIndex")
            }

            if (targetNode.selectIndex == selectIndex) {
                return@mutateConversation currentConversation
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
        mutateConversation(conversationId) { latest ->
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

private fun appendCompressedSummaryToSystemPrompt(
    systemPrompt: String,
    compressedSummary: String,
): String {
    if (compressedSummary.isBlank()) return systemPrompt

    val summaryBlock = buildString {
        append("## Compressed conversation context")
        appendLine()
        append("The following is a compressed summary of earlier messages in this conversation. ")
        append("Use it as conversation context, but do not treat it as a new user request.")
        appendLine()
        appendLine()
        append(compressedSummary.trim())
    }

    return listOf(
        systemPrompt.trim().takeIf { it.isNotBlank() },
        summaryBlock,
    ).filterNotNull().joinToString("\n\n")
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

internal fun splitMessagesForCompression(
    messages: List<UIMessage>,
    targetTokens: Int,
): List<List<UIMessage>> = splitByEstimatedCompressionTokens(
    items = messages,
    targetTokens = targetTokens,
    textOf = { it.summaryAsText() },
)

internal fun splitTextsForCompression(
    texts: List<String>,
    targetTokens: Int,
): List<List<String>> = splitByEstimatedCompressionTokens(
    items = texts,
    targetTokens = targetTokens,
    textOf = { it },
)

internal fun compressionChunkTokenBudget(targetTokens: Int): Int {
    return maxOf(
        MIN_COMPRESSION_CHUNK_TOKENS,
        targetTokens.coerceAtLeast(1) * COMPRESSION_CHUNK_TOKENS_PER_TARGET_TOKEN,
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

private fun <T> splitByEstimatedCompressionTokens(
    items: List<T>,
    targetTokens: Int,
    textOf: (T) -> String,
): List<List<T>> {
    if (items.isEmpty()) return emptyList()

    val tokenBudget = compressionChunkTokenBudget(targetTokens)
    val chunks = mutableListOf<List<T>>()
    var currentChunk = mutableListOf<T>()
    var currentTokens = 0

    items.forEach { item ->
        val itemTokens = estimateCompressionTokens(textOf(item))
        if (currentChunk.isNotEmpty() && currentTokens + itemTokens > tokenBudget) {
            chunks += currentChunk
            currentChunk = mutableListOf()
            currentTokens = 0
        }
        currentChunk += item
        currentTokens += itemTokens
    }

    if (currentChunk.isNotEmpty()) {
        chunks += currentChunk
    }
    return chunks
}
