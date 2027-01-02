package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.model.undoLastCompression
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.PersistedConversationNodes
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

private const val IDLE_TIMEOUT_MS = 5_000L

internal enum class CompressionSource { MANUAL, PRE_SEND_AUTO, MID_TURN_AUTO }

internal class AutoCompressionProgress(
    val source: CompressionSource,
    val estimatedTokens: Long,
    val triggerTokens: Int,
    private val job: Job,
) {
    fun cancel() = job.cancel()
}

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
    internal val autoCompressionProgress = MutableStateFlow<AutoCompressionProgress?>(null)
    internal val compressionCompleted = MutableSharedFlow<Int>(extraBufferCapacity = 4)

    // Cancel only the compression child. The generation owner still controls the entire turn.
    internal suspend fun runAutoCompression(
        source: CompressionSource,
        estimatedTokens: Long,
        triggerTokens: Int,
        compress: suspend () -> Result<Unit>,
    ): Result<Unit> = coroutineScope {
        val child = async {
            val progress = AutoCompressionProgress(source, estimatedTokens, triggerTokens, currentCoroutineContext()[Job]!!)
            autoCompressionProgress.value = progress
            try {
                compress()
            } finally {
                autoCompressionProgress.compareAndSet(progress, null)
            }
        }
        try {
            child.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.success(Unit)
        }
    }

    // 生成任务（内聚在 session 中）
    private val _generationJob = MutableStateFlow<Job?>(null)
    val generationJob: StateFlow<Job?> = _generationJob.asStateFlow()
    val isGenerating: Boolean get() = _generationJob.value?.isActive == true
    val isInUse: Boolean get() = refCount.get() > 0 || getJob()?.isCompleted == false

    // 空闲检查任务
    private var idleCheckJob: Job? = null

    fun acquire(): Int = refCount.incrementAndGet().also {
        cancelIdleCheck()
    }

    fun release(): Int = refCount.decrementAndGet().also {
        if (it <= 0) scheduleIdleCheck()
    }

    internal inline fun <T> releaseAfter(block: () -> T): T = try {
        block()
    } finally {
        release()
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

    @Synchronized
    private fun scheduleIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            if (!isInUse) {
                onIdle(id)
            }
        }
    }

    @Synchronized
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


// The idle timer belongs to one instance. A delayed callback must never evict its successor.
internal fun java.util.concurrent.ConcurrentHashMap<Uuid, ConversationSession>.acquireSession(
    id: Uuid,
    create: (Uuid) -> ConversationSession,
): ConversationSession = checkNotNull(compute(id) { key, current ->
    (current ?: create(key)).also { it.acquire() }
})

internal fun java.util.concurrent.ConcurrentHashMap<Uuid, ConversationSession>.evictIdle(
    expected: ConversationSession,
): Boolean {
    var removed = false
    computeIfPresent(expected.id) { _, current ->
        if (current !== expected || current.isInUse) current else {
            removed = true
            null
        }
    }
    if (removed) expected.cleanup()
    return removed
}
