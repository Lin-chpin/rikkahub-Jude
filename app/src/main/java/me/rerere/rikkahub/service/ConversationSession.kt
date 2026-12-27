package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.voice.VoiceCallSpeechSource
import me.rerere.rikkahub.data.model.undoLastCompression
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.PersistedConversationNodes
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

private const val TAG = "ConversationSession"
private const val IDLE_TIMEOUT_MS = 5_000L

class ConversationSession(
    val id: Uuid,
    initial: Conversation,
    private val scope: CoroutineScope,
    private val onIdle: (Uuid) -> Unit,
) {
    private val initializationMutex = Mutex()
    private val persistenceMutex = Mutex()
    private val stateLock = Any()
    @Volatile
    private var persistedMessageNodes: PersistedConversationNodes? = null

    internal fun recordPersistedNodes(baseline: PersistedConversationNodes?) {
        persistedMessageNodes = baseline
    }

    internal fun persistedNodes(): PersistedConversationNodes? = persistedMessageNodes

    internal fun persistedNodesOf(conversation: Conversation): PersistedConversationNodes? =
        persistedMessageNodes?.takeIf { it.nodes === conversation.messageNodes }

    internal fun rollbackUncommittedState(expected: Conversation, previous: Conversation) = synchronized(stateLock) {
        if (state.value === expected) state.value = previous
    }

    @Volatile
    var deleted: Boolean = false
        private set

    fun markDeleted() = synchronized(stateLock) { deleted = true }

    internal fun restoreState(conversation: Conversation, baseline: PersistedConversationNodes? = null) = synchronized(stateLock) {
        deleted = false
        recordPersistedNodes(baseline)
        state.value = conversation
        stateInitialized = true
    }

    @Volatile
    private var stateInitialized = false

    // A pending node belongs only to the display, never to generation or persistent history.
    internal val pendingUserNode = MutableStateFlow<MessageNode?>(null)

    internal fun initializedConversation(): Conversation? = synchronized(stateLock) {
        if (stateInitialized && !deleted) state.value else null
    }

    suspend fun initializeState(load: suspend () -> Conversation): Conversation =
        initializationMutex.withLock {
            if (!stateInitialized) {
                val loaded = load()
                // A live update may win while Room is loading. Never replace that newer state.
                synchronized(stateLock) {
                    if (!stateInitialized) {
                        state.value = loaded
                        stateInitialized = true
                    }
                }
            }
            state.value
        }

    fun replaceState(conversation: Conversation) {
        updateState { conversation }
    }

    fun updateState(update: (Conversation) -> Conversation): Conversation = synchronized(stateLock) {
        check(!deleted) { "Conversation has been deleted" }
        update(state.value).also {
            stateInitialized = true
            state.value = it
        }
    }

    // A late callback cannot turn an unloaded placeholder into authoritative persisted state.
    fun updateInitializedState(update: (Conversation) -> Conversation): Conversation = synchronized(stateLock) {
        if (!stateInitialized || deleted) state.value else updateState(update)
    }

    fun updateGenerationState(
        expectedJob: Job,
        allowCancelled: Boolean = false,
        update: (Conversation) -> Conversation,
    ): Conversation = updateState { current ->
        if (getJob() !== expectedJob || (!allowCancelled && !expectedJob.isActive)) current else update(current)
    }

    // Read/transform/commit share this boundary; locking only a prebuilt snapshot is too late.
    suspend fun <T> withPersistence(block: suspend () -> T): T = persistenceMutex.withLock { block() }
    // 会话状态
    val state = MutableStateFlow(initial)

    // 原子引用计数
    private val refCount = AtomicInteger(0)

    // 处理状态（如 OCR 识别中）
    val processingStatus = MutableStateFlow<String?>(null)
    internal val voiceCallSpeech = VoiceCallSpeechSource()

    // 生成任务（内聚在 session 中）
    private val _generationJob = MutableStateFlow<Job?>(null)
    val generationJob: StateFlow<Job?> = _generationJob.asStateFlow()
    val isGenerating: Boolean get() = _generationJob.value?.isActive == true
    val isInUse: Boolean get() = refCount.get() > 0 || isGenerating

    // 空闲检查任务
    private var idleCheckJob: Job? = null

    fun acquire(): Int = refCount.incrementAndGet().also {
        cancelIdleCheck()
        Log.d(TAG, "acquire $id (refs=$it)")
    }

    fun release(): Int = refCount.decrementAndGet().also {
        Log.d(TAG, "release $id (refs=$it)")
        if (it <= 0) scheduleIdleCheck()
    }

    // 作用域 API - 短请求（REST）
    inline fun <T> withRef(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    // 作用域 API - 长连接（SSE、挂起函数）
    suspend inline fun <T> withRefSuspend(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    fun setJob(job: Job?) = synchronized(stateLock) {
        _generationJob.getAndUpdate { job }?.cancel()
        job?.invokeOnCompletion {
            // A cancelled previous job can complete after a replacement job
            // has already been installed. Only the current job may clear the
            // session's generation state.
            if (_generationJob.compareAndSet(job, null)) {
                if (refCount.get() <= 0) {
                    scheduleIdleCheck()
                }
            }
        }
        job?.start()
    }

    internal fun undoCompressionState(
        current: Conversation,
        busyMessage: String,
        unavailableMessage: String,
    ): Conversation = synchronized(stateLock) {
        // The persistence callback already owns this lock, also used when registering a new reply.
        check(getJob()?.isCompleted != false) { busyMessage }
        checkNotNull(current.undoLastCompression()) { unavailableMessage }
    }

    fun getJob(): Job? = _generationJob.value

    private fun scheduleIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            if (refCount.get() <= 0 && !isGenerating) {
                onIdle(id)
            }
        }
    }

    private fun cancelIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = null
    }

    fun cleanup() {
        _generationJob.value?.cancel()
        _generationJob.value = null
        idleCheckJob?.cancel()
        idleCheckJob = null
    }
}
