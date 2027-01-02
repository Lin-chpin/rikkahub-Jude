package me.rerere.rikkahub.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.repository.allowsPollingReply
import me.rerere.rikkahub.data.repository.lastMessageForDelivery
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskReplySource
import me.rerere.rikkahub.data.mcp.standaloneMcpTaskRecord
import me.rerere.rikkahub.data.mcp.withMcpTaskRecord
import me.rerere.rikkahub.data.db.entity.RecycleBinEntry
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.AssistantAlbumBusyException
import me.rerere.rikkahub.data.repository.AssistantAlbumImage
import me.rerere.rikkahub.data.repository.PersistedConversationNodes
import me.rerere.rikkahub.data.repository.removeAlbumImage
import java.time.Instant
import kotlin.uuid.Uuid

internal fun Conversation.rollbackSummarySave(attempt: Conversation, previous: Conversation): Conversation {
    if (id != attempt.id || assistantId != attempt.assistantId ||
        compressedSummary != attempt.compressedSummary ||
        compressedSummaryStateJson != attempt.compressedSummaryStateJson ||
        compressedMessageNodeIds != attempt.compressedMessageNodeIds
    ) return this
    // Restore the summary and coverage as one unit, keeping any later stream frames.
    return copy(
        compressedSummary = previous.compressedSummary,
        compressedSummaryStateJson = previous.compressedSummaryStateJson,
        compressedMessageNodeIds = previous.compressedMessageNodeIds,
        compressionUndoSnapshot = if (compressionUndoSnapshot == attempt.compressionUndoSnapshot) previous.compressionUndoSnapshot else compressionUndoSnapshot,
        compressionTimeMode = if (compressionTimeMode == attempt.compressionTimeMode) previous.compressionTimeMode else compressionTimeMode,
        compressionTimeModeConfirmed = if (compressionTimeModeConfirmed == attempt.compressionTimeModeConfirmed) previous.compressionTimeModeConfirmed else compressionTimeModeConfirmed,
        autoCompressConfig = if (autoCompressConfig == attempt.autoCompressConfig) previous.autoCompressConfig else autoCompressConfig,
    ).normalizeCompressionState()
}

/** Coordinates persisted mutations with the live session; callers supply intent, not old snapshots. */
internal class ConversationPersistence(
    private val repository: ConversationRepository,
    private val filesManager: FilesManager,
    private val acquireSession: (Uuid) -> ConversationSession,
    private val unread: UnreadConversationTracker,
) {
    suspend fun mutateConversation(
        conversationId: Uuid,
        update: (Conversation) -> Conversation,
    ): Conversation = mutate(conversationId, update = update)

    suspend fun mutateMessage(
        conversationId: Uuid,
        messageId: Uuid,
        update: (Conversation) -> Conversation,
    ): Conversation = mutate(conversationId, target = { node -> node.messages.any { it.id == messageId } }, update = update)

    suspend fun mutateNode(
        conversationId: Uuid,
        nodeId: Uuid,
        update: (Conversation) -> Conversation,
    ): Conversation = mutate(conversationId, target = { it.id == nodeId }, update = update)

    suspend fun mutateMetadata(
        conversationId: Uuid,
        update: (Conversation) -> Conversation,
    ): Conversation = mutate(conversationId, metadataOnly = true, update = update)

    suspend fun deleteAssistantAlbumImage(
        image: AssistantAlbumImage,
        fileInUseByLiveSession: () -> Boolean,
    ): Boolean {
        val session = acquireSession(image.conversationId)
        return session.releaseAfter {
            session.withPersistenceIO {
                if (session.deleted) return@withPersistenceIO false
                session.initializeState { loadPersistedConversation(session) ?: session.state.value }
                hydrateIfNeeded(session)
                var previous: Conversation? = null
                val updated = session.updateState { current ->
                    // A cancelled generation can still publish its last frame before its job completes.
                    if (session.getJob()?.isCompleted == false) throw AssistantAlbumBusyException()
                    current.removeAlbumImage(image)?.also { previous = current } ?: current
                }
                val before = previous ?: return@withPersistenceIO false
                withContext(NonCancellable + Dispatchers.IO) {
                    val baseline = try {
                        repository.updateAlbumConversation(updated, session.persistedNodes(), image)
                    } catch (error: Exception) {
                        session.rollbackUncommittedState(updated, before)
                        throw error
                    }
                    if (baseline == null) {
                        session.rollbackUncommittedState(updated, before)
                        return@withContext false
                    }
                    session.recordPersistedNodes(baseline)
                    repository.deleteAlbumFileIfUnreferenced(image.imageUrl) {
                        if (!fileInUseByLiveSession()) filesManager.deleteUnreferencedAlbumFile(image.imageUrl)
                    }
                    true
                }
            }
        }
    }

    suspend fun appendUserMessage(
        conversationId: Uuid,
        node: MessageNode,
        prepare: (Conversation) -> Conversation,
    ): Conversation = mutate(conversationId, node, update = prepare)

    suspend fun updateSummary(
        conversationId: Uuid,
        update: (Conversation) -> Conversation,
    ): Conversation = mutate(conversationId, summaryOnly = true, update = update)

    private suspend fun mutate(
        conversationId: Uuid,
        appendedNode: MessageNode? = null,
        summaryOnly: Boolean = false,
        metadataOnly: Boolean = false,
        target: ((MessageNode) -> Boolean)? = null,
        update: (Conversation) -> Conversation,
    ): Conversation {
        val session = acquireSession(conversationId)
        return session.releaseAfter {
            session.withPersistenceIO {
                check(!session.deleted) { "Conversation has been deleted" }
                session.initializeState {
                    loadPersistedConversation(
                        session, allowPartial = appendedNode != null || summaryOnly || metadataOnly || target != null,
                    ) ?: session.state.value
                }
                val targetId = if (appendedNode == null && !summaryOnly && !metadataOnly) {
                    session.state.value.prepareMutation(target) { hydrateIfNeeded(session) }
                } else null
                var previous = session.state.value
                var removed: Uuid? = null
                var appendBaseline: PersistedConversationNodes? = null
                var replacedNodes = false
                val updated = session.updateState { current ->
                    previous = current
                    val changed = update(current)
                    if (summaryOnly || metadataOnly) check(changed.messageNodes === current.messageNodes)
                    if (targetId != null && changed.messageNodes.none { it.id == targetId }) removed = targetId
                    val draft = removed?.let { changed.afterVisibleDeletion(current, it) } ?: changed
                    // Plain text edits invalidate the model's previous entry IDs and rendered content.
                    val base = if (draft.compressedSummary != current.compressedSummary &&
                        draft.compressedSummaryStateJson != null &&
                        draft.compressedSummaryStateJson == current.compressedSummaryStateJson
                    ) draft.copy(compressedSummaryStateJson = null) else draft
                    // Streaming can change live nodes before the next full save. Only append to a known durable prefix.
                    replacedNodes = base.messageNodes !== current.messageNodes
                    if (appendedNode != null && !replacedNodes) {
                        appendBaseline = session.persistedNodesOf(current)
                    }
                    if (appendedNode == null) base.normalizeCompressionState() else base.copy(
                        messageNodes = base.messageNodes + appendedNode,
                        updateAt = Instant.now(),
                    ).normalizeCompressionState()
                }
                val baseline = appendBaseline
                if (appendedNode != null) {
                    try {
                        // A cancelled send must still know whether the attachment reference was committed.
                        withContext(NonCancellable) {
                            if (baseline == null) {
                                persistConversationSnapshot(session, updated)
                            } else {
                                session.recordPersistedNodes(repository.appendMessageNode(updated, appendedNode, baseline))
                            }
                        }
                    } catch (error: Exception) {
                        session.rollbackUncommittedState(updated, previous)
                        throw error
                    }
                    // A pure append never removes files. Avoid rescanning both histories on first save.
                    if (replacedNodes) {
                        checkFilesDelete(session.state.value, previous)
                    }
                } else {
                    try {
                        persistConversationSnapshot(session, updated, removed, metadataOnly)
                    } catch (error: Exception) {
                        if (target != null || metadataOnly) session.rollbackUncommittedState(updated, previous)
                        if (updated.messageNodes === previous.messageNodes &&
                            (updated.compressedSummary != previous.compressedSummary ||
                                updated.compressedSummaryStateJson != previous.compressedSummaryStateJson ||
                                updated.compressedMessageNodeIds != previous.compressedMessageNodeIds ||
                                updated.compressionUndoSnapshot != previous.compressionUndoSnapshot ||
                                updated.autoCompressConfig != previous.autoCompressConfig ||
                                updated.compressionTimeMode != previous.compressionTimeMode ||
                                updated.compressionTimeModeConfirmed != previous.compressionTimeModeConfirmed)
                        ) {
                            session.updateInitializedState { it.rollbackSummarySave(updated, previous) }
                        }
                        throw error
                    }
                    checkFilesDelete(session.state.value, previous, targetId)
                }
                if (updated.messageNodes.isEmpty()) unread.clear(conversationId)
                else if (updated.assistantId != previous.assistantId) unread.move(conversationId, updated.assistantId)
                updated
            }
        }
    }

    suspend fun persistConversation(conversationId: Uuid, generationJob: Job? = null, replyId: Uuid? = null) {
        val session = acquireSession(conversationId)
        session.releaseAfter {
            session.withPersistenceIO {
                if (session.deleted) return@withPersistenceIO
                session.initializeState {
                    loadPersistedConversation(session, allowPartial = true) ?: session.state.value
                }
                val saved = session.state.value
                persistConversationSnapshot(session, saved)
                // Keep the read marker ordered with deletion and moves under this same session lock.
                if (replyId != null && generationJob?.isActive == true && session.getJob() === generationJob &&
                    saved.messageNodes.any { it.currentMessage.id == replyId }
                ) unread.markUnread(conversationId, saved.assistantId)
            }
        }
    }

    suspend fun updateStoredConversation(
        conversationId: Uuid,
        metadataOnly: Boolean = false,
        taskId: String? = null,
        update: (Conversation) -> Conversation,
    ) {
        val session = acquireSession(conversationId)
        session.releaseAfter {
            session.withPersistenceIO {
                // An auxiliary request must not recreate a conversation deleted while it was running.
                if (session.deleted || !repository.existsConversationById(conversationId)) return@withPersistenceIO
                session.initializeState { requireNotNull(loadPersistedConversation(session, allowPartial = metadataOnly || taskId != null)) }
                if (taskId != null) loadArchivedTaskIfNeeded(session, taskId)
                else if (!metadataOnly) hydrateIfNeeded(session)
                val updated = session.updateState { current ->
                    update(current).also { if (metadataOnly) check(it.messageNodes === current.messageNodes) }
                        .normalizeCompressionState()
                }
                persistConversationSnapshot(session, updated, metadataOnly = metadataOnly)
            }
        }
    }

    suspend fun saveMcpTaskSummary(
        conversationId: Uuid,
        taskId: String,
        update: (Conversation) -> Conversation,
    ) {
        val session = acquireSession(conversationId)
        session.releaseAfter {
            session.withPersistenceIO {
                if (session.deleted || !repository.existsConversationById(conversationId)) throw StaleTaskRecord()
                session.initializeState { requireNotNull(loadPersistedConversation(session, allowPartial = true)) }
                loadArchivedTaskIfNeeded(session, taskId)
                session.commitTaskSummary(taskId, update) { persistConversationSnapshot(session, it) }
            }
        }
    }

    // Active cards are never archived by normal compression. A manually selected old
    // card must be restored before editing it, or the write would create a duplicate.
    private suspend fun loadArchivedTaskIfNeeded(session: ConversationSession, taskId: String) {
        val live = session.state.value
        if (live.hasUnloadedCompressedNodes && live.standaloneMcpTaskRecord(taskId) == null &&
            repository.hasTaskRecord(live.id, taskId)
        ) hydrateIfNeeded(session)
    }

    suspend fun upsertMcpTaskRecord(
        conversationId: Uuid,
        assistant: Assistant,
        taskId: String,
        replyMessage: UIMessage?,
        canUpdate: (McpTaskRecord?) -> Boolean,
        canDeliver: () -> Boolean,
        transform: (McpTaskRecord?, Boolean) -> McpTaskRecord,
    ): McpTaskCommitResult? {
        val session = acquireSession(conversationId)
        return session.releaseAfter {
            session.writeTaskRecord(
                assistant.id, taskId, canUpdate, transform,
                canDeliver = canDeliver, replyMessage = replyMessage,
                exists = { repository.existsConversationById(conversationId) },
                load = { requireNotNull(loadPersistedConversation(session, allowPartial = true)) },
                prepare = { loadArchivedTaskIfNeeded(session, taskId) },
                persist = { persistConversationSnapshot(session, it) },
                onDelivered = { unread.markUnread(conversationId, assistant.id) },
            )
        }
    }

    suspend fun appendExternalMessage(
        conversationId: Uuid,
        assistant: Assistant,
        message: UIMessage,
        createIfMissing: Boolean = false,
        canAppend: suspend () -> Boolean,
    ): Boolean {
        val session = acquireSession(conversationId)
        return session.releaseAfter {
            session.withPersistenceIO {
                if (session.deleted) return@withPersistenceIO false
                if (!createIfMissing && !repository.existsConversationById(conversationId)) return@withPersistenceIO false
                session.initializeState {
                    loadPersistedConversation(session, allowPartial = true)
                        ?: newExternalConversation(conversationId, assistant)
                }
                if (session.isGenerating || !canAppend()) return@withPersistenceIO false
                val updated = session.updateState { current ->
                    if (session.isGenerating || current.assistantId != assistant.id) current else current.copy(
                        messageNodes = current.messageNodes + message.toMessageNode(), updateAt = Instant.now(),
                    )
                }
                if (updated.messageNodes.none { it.messages.any { candidate -> candidate.id == message.id } }) return@withPersistenceIO false
                persistConversationSnapshot(session, updated)
                unread.markUnread(conversationId, updated.assistantId)
                true
            }
        }
    }

    internal suspend fun deleteOwnedConversation(id: Uuid, owner: String): Int {
        val session = acquireSession(id)
        return session.releaseAfter {
            session.withPersistenceIO {
                val count = repository.deleteOwnedConversation(id.toString(), owner)
                session.markDeleted()
                unread.clear(id)
                count
            }
        }
    }

    suspend fun trashConversation(conversation: Conversation, fallbackTitle: String): RecycleBinEntry? {
        val session = acquireSession(conversation.id)
        return session.releaseAfter {
            session.withPersistenceIO {
                val entry = repository.trashConversation(conversation.id, fallbackTitle)
                if (entry != null) {
                    session.markDeleted()
                    unread.clear(conversation.id)
                }
                entry
            }
        }
    }

    suspend fun restoreTrashedConversation(id: String, restore: suspend () -> Conversation?): Boolean {
        val entry = withContext(Dispatchers.IO) { repository.recycleBinEntry(id) } ?: return false
        val conversationId = entry.conversationId?.let(Uuid::parse) ?: return false
        val session = acquireSession(conversationId)
        return session.releaseAfter {
            session.withPersistenceIO {
                val conversation = restore() ?: return@withPersistenceIO false
                val persisted = repository.getPersistedConversation(conversationId)
                session.restoreState(persisted?.first ?: conversation, persisted?.second)
                true
            }
        }
    }

    suspend fun deleteConversation(conversation: Conversation, deleteFiles: Boolean): Conversation {
        val session = acquireSession(conversation.id)
        return session.releaseAfter {
            session.withPersistenceIO {
                val snapshot = repository.getConversationById(conversation.id) ?: conversation
                repository.deleteConversation(snapshot, deleteFiles)
                session.markDeleted()
                unread.clear(conversation.id)
                snapshot
            }
        }
    }

    suspend fun restoreConversation(conversation: Conversation) {
        val session = acquireSession(conversation.id)
        session.releaseAfter {
            session.withPersistenceIO {
                if (repository.existsConversationById(conversation.id)) return@withPersistenceIO
                val baseline = repository.insertConversation(conversation)
                session.restoreState(conversation, baseline)
            }
        }
    }

    suspend fun finishConversationDeletion(conversation: Conversation) {
        val session = acquireSession(conversation.id)
        session.releaseAfter {
            session.withPersistenceIO {
                if (!repository.existsConversationById(conversation.id)) {
                    repository.deleteUnreferencedChatFiles(conversation.files)
                }
            }
        }
    }

    internal suspend fun loadPersistedConversation(
        session: ConversationSession,
        allowPartial: Boolean = false,
    ): Conversation? = withContext(Dispatchers.IO) {
        val (conversation, baseline) = if (allowPartial) {
            repository.getPersistedConversationVisibleOnly(session.id)
        } else {
            repository.getPersistedConversation(session.id)
        } ?: return@withContext null
        session.recordPersistedNodes(baseline)
        conversation
    }

    internal suspend fun ensureFullHistoryLoaded(conversationId: Uuid) {
        val session = acquireSession(conversationId)
        session.releaseAfter {
            session.withPersistenceIO {
                if (session.deleted) return@withPersistenceIO
                hydrateIfNeeded(session)
            }
        }
    }

    private suspend fun hydrateIfNeeded(session: ConversationSession): Conversation {
        val current = session.state.value
        if (!current.hasUnloadedCompressedNodes) return current
        val (full, baseline) = repository.getPersistedConversation(session.id) ?: return current
        return session.updateState { live ->
            if (!live.hasUnloadedCompressedNodes) return@updateState live
            val liveById = live.messageNodes.associateBy { it.id }
            val merged = mutableListOf<MessageNode>()
            val seen = hashSetOf<Uuid>()
            for (node in full.messageNodes) {
                merged += liveById[node.id] ?: node
                seen += node.id
            }
            for (node in live.messageNodes) {
                if (node.id !in seen) merged += node
            }
            session.recordPersistedNodes(baseline)
            live.copy(
                messageNodes = merged,
                hasUnloadedCompressedNodes = false,
                unloadedCompressedNodeCount = 0,
                unloadedGapsBefore = emptySet(),
                unloadedReplyPositions = emptyList(),
                storedNodeOrder = emptyList(),
                unloadedLastTurn = null,
                unloadedTailPosition = 0,
            ).normalizeCompressionState()
        }
    }

    private suspend fun persistConversationSnapshot(
        session: ConversationSession,
        conversation: Conversation,
        deletedId: Uuid? = null,
        metadataOnly: Boolean = false,
    ) {
        val baselineBeforeSave = session.persistedNodes()
        if (metadataOnly && baselineBeforeSave != null) {
            session.recordPersistedNodes(repository.saveMetadata(conversation, baselineBeforeSave))
            return
        }
        if (baselineBeforeSave != null && (deletedId != null ||
            (conversation.hasUnloadedCompressedNodes && baselineBeforeSave.visibleIndices != null &&
                baselineBeforeSave.nodes.indices.all { baselineBeforeSave.nodes[it].id == conversation.messageNodes.getOrNull(it)?.id }))
        ) {
            session.recordPersistedNodes(repository.saveVisibleChanges(conversation, baselineBeforeSave, deletedId))
            return
        }
        // Structural edits require the hidden rows before a full reconciliation.
        val toSave = if (conversation.hasUnloadedCompressedNodes) hydrateIfNeeded(session) else conversation
        check(!toSave.hasUnloadedCompressedNodes)
        val exists = repository.existsConversationById(toSave.id)
        if (!exists && toSave.title.isBlank() && toSave.messageNodes.isEmpty()) return
        val baseline = if (exists) repository.updateConversation(toSave, session.persistedNodes())
        else repository.insertConversation(toSave)
        session.recordPersistedNodes(baseline)
    }

    private suspend fun checkFilesDelete(newConversation: Conversation, oldConversation: Conversation, targetId: Uuid? = null) {
        if (newConversation.messageNodes === oldConversation.messageNodes) return
        fun Conversation.affectedFiles() = if (targetId == null) files
        else copy(messageNodes = messageNodes.filter { it.id == targetId }).files
        val oldFiles = oldConversation.affectedFiles()
        if (oldFiles.isEmpty()) return
        val newFiles = newConversation.affectedFiles()
        val deletedFiles = oldFiles.filter { file ->
            newFiles.none { it == file }
        }
        if (deletedFiles.isNotEmpty()) {
            repository.deleteUnreferencedChatFiles(deletedFiles)
        }
    }

    suspend fun persistGeneration(conversationId: Uuid, expectedJob: Job) {
        val session = acquireSession(conversationId)
        session.releaseAfter {
            session.withPersistenceIO {
                if (!session.deleted && session.getJob() === expectedJob) {
                    persistConversationSnapshot(session, session.state.value)
                }
            }
        }
    }
}

private suspend fun <T> ConversationSession.withPersistenceIO(block: suspend () -> T): T {
    var completed: Result<T>? = null
    return try {
        withContext(Dispatchers.IO) {
            withPersistence(block).also { completed = Result.success(it) }
        }
    } catch (cancelled: CancellationException) {
        // Cancellation on dispatch back must not tell the sender to discard already committed attachments.
        (completed ?: throw cancelled).getOrThrow()
    }
}

internal suspend fun Conversation.prepareMutation(
    target: ((MessageNode) -> Boolean)?,
    hydrate: suspend () -> Unit,
): Uuid? {
    val node = target?.let { messageNodes.firstOrNull(it) }
    if (node != null && node.id !in compressedMessageNodeIds) return node.id
    if (hasUnloadedCompressedNodes) hydrate()
    return null
}

internal fun Conversation.afterVisibleDeletion(before: Conversation, removed: Uuid): Conversation {
    if (!hasUnloadedCompressedNodes) return this
    val index = before.messageNodes.indexOfFirst { it.id == removed }
    check(index >= 0 && removed !in before.compressedMessageNodeIds)
    val next = messageNodes.getOrNull(index)?.id
    val gaps = unloadedGapsBefore.toMutableSet()
    if (gaps.remove(removed) && next != null && index > 0) gaps.add(next)
    if (index == 0 && next != null) gaps.remove(next)
    return copy(
        storedNodeOrder = storedNodeOrder - removed,
        unloadedGapsBefore = gaps,
        unloadedReplyPositions = unloadedReplyPositions.map { (position, task) ->
            if (position > index) position - 1 to task else position to task
        },
        unloadedTailPosition = if (unloadedTailPosition > index) unloadedTailPosition - 1 else unloadedTailPosition,
    )
}

// Called under the persistence lock. Keep the user's text visible until the write succeeds.
internal suspend fun ConversationSession.commitTaskSummary(
    taskId: String,
    update: (Conversation) -> Conversation,
    persist: suspend (Conversation) -> Unit,
) {
    val before = checkNotNull(initializedConversation())
    val original = before.standaloneMcpTaskRecord(taskId) ?: throw StaleTaskRecord()
    val saved = update(before).normalizeCompressionState()
    val replacement = checkNotNull(saved.standaloneMcpTaskRecord(taskId))
    persist(saved)
    // A stream can publish new frames during I/O. Only merge into the same unchanged card.
    updateInitializedState { live ->
        when {
            live === before -> saved
            live.id != before.id || live.assistantId != before.assistantId -> live
            live.standaloneMcpTaskRecord(taskId) != original -> live
            else -> live.withMcpTaskRecord(replacement).normalizeCompressionState()
        }
    }
}

internal data class McpTaskCommitResult(
    val record: McpTaskRecord,
    val replyDelivered: Boolean,
    val continuesReplyGroup: Boolean,
)

private fun Conversation.continuesPollingGroup(taskId: String): Boolean {
    for (index in messageNodes.indices.reversed()) {
        val node = messageNodes[index]
        if (node.id in compressedMessageNodeIds) return false
        val message = node.currentMessage
        if (message.mcpTaskRecord()?.active != true) return message.mcpTaskReplySource()?.taskId == taskId
        if (hasUnloadedCompressedNodes && node.id in unloadedGapsBefore) return false
    }
    return false
}

internal fun Conversation.canReceivePollingReply(): Boolean = lastMessageForDelivery().allowsPollingReply()

internal suspend fun ConversationSession.writeTaskRecord(
    assistantId: Uuid,
    taskId: String,
    canUpdate: (McpTaskRecord?) -> Boolean,
    transform: (McpTaskRecord?, Boolean) -> McpTaskRecord,
    canDeliver: () -> Boolean = { true },
    replyMessage: UIMessage? = null,
    exists: suspend () -> Boolean,
    load: suspend () -> Conversation,
    prepare: suspend () -> Unit = {},
    onDelivered: suspend () -> Unit = {},
    persist: suspend (Conversation) -> Unit,
): McpTaskCommitResult? {
    val writer = currentCoroutineContext().job
    var result: McpTaskCommitResult? = null
    do {
        var waitFor: Job? = null
        // Finish committing billed actions, but never shield the wait for an unrelated foreground job.
        withContext(NonCancellable) {
            withPersistenceIO {
                if (deleted || !exists()) return@withPersistenceIO
                initializeState { load() }
                prepare()
                var previous = state.value
                val updated = updateState { current ->
                    previous = current
                    val old = current.standaloneMcpTaskRecord(taskId)
                    if (current.id != id || current.assistantId != assistantId ||
                        old?.active == false || !canUpdate(old)
                    ) return@updateState current
                    // New nodes move the tail targeted by generation. Never join a writer under its own lock.
                    if (old == null) {
                        waitFor = getJob()?.takeUnless { it.isCompleted }
                        if (waitFor != null) return@updateState current
                    }
                    // A completed foreground turn may have replaced the tail while the first insert waited.
                    val safe = writer.isActive && !isGenerating && pendingUserNode.value == null &&
                        !VoiceCallSessionRegistry.isActive() && canDeliver() && current.canReceivePollingReply()
                    val reply = replyMessage.takeIf { safe }
                    val record = transform(old, safe)
                    require(record.taskId == taskId)
                    // Decide against the committed tail. A foreground turn could have arrived during inference.
                    val continuesGroup = reply != null && current.continuesPollingGroup(taskId)
                    result = McpTaskCommitResult(record, reply != null, continuesGroup)
                    val ledger = current.withMcpTaskRecord(record)
                    if (reply == null) ledger else ledger.copy(
                        messageNodes = ledger.messageNodes + reply.toMessageNode(), updateAt = Instant.now(),
                    )
                }
                if (result == null) return@withPersistenceIO
                try {
                    persist(updated)
                } catch (error: Exception) {
                    rollbackUncommittedState(updated, previous)
                    throw error
                }
                if (result?.replyDelivered == true) onDelivered()
            }
        }
        waitFor?.join()
    } while (waitFor != null)
    return result
}
