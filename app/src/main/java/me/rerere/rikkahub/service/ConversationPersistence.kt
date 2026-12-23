package me.rerere.rikkahub.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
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
    private val sessionFor: (Uuid) -> ConversationSession,
) {
    suspend fun mutateConversation(
        conversationId: Uuid,
        update: (Conversation) -> Conversation,
    ): Conversation = mutate(conversationId, update = update)

    suspend fun deleteAssistantAlbumImage(
        image: AssistantAlbumImage,
        fileInUseByLiveSession: () -> Boolean,
    ): Boolean {
        val session = sessionFor(image.conversationId)
        return session.withRefSuspend {
            session.withPersistence {
                if (session.deleted) return@withPersistence false
                session.initializeState { loadPersistedConversation(session) ?: session.state.value }
                var previous: Conversation? = null
                val updated = session.updateState { current ->
                    // A cancelled generation can still publish its last frame before its job completes.
                    if (session.getJob()?.isCompleted == false) throw AssistantAlbumBusyException()
                    current.removeAlbumImage(image)?.also { previous = current } ?: current
                }
                val before = previous ?: return@withPersistence false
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
        message: UIMessage,
        prepare: (Conversation) -> Conversation,
    ): Conversation = mutate(conversationId, message.toMessageNode(), prepare)

    private suspend fun mutate(
        conversationId: Uuid,
        appendedNode: MessageNode? = null,
        update: (Conversation) -> Conversation,
    ): Conversation {
        val session = sessionFor(conversationId)
        return session.withRefSuspend {
            session.withPersistence {
                check(!session.deleted) { "Conversation has been deleted" }
                session.initializeState {
                    loadPersistedConversation(session) ?: session.state.value
                }
                var previous = session.state.value
                var appendBaseline: PersistedConversationNodes? = null
                val updated = session.updateState { current ->
                    previous = current
                    val draft = update(current)
                    // Plain text edits invalidate the model's previous entry IDs and rendered content.
                    val base = if (draft.compressedSummary != current.compressedSummary &&
                        draft.compressedSummaryStateJson != null &&
                        draft.compressedSummaryStateJson == current.compressedSummaryStateJson
                    ) draft.copy(compressedSummaryStateJson = null) else draft
                    // Streaming can change live nodes before the next full save. Only append to a known durable prefix.
                    if (appendedNode != null && base.messageNodes === current.messageNodes) {
                        appendBaseline = session.persistedNodesOf(current)
                    }
                    if (appendedNode == null) base.normalizeCompressionState() else base.copy(
                        messageNodes = base.messageNodes + appendedNode,
                        updateAt = Instant.now(),
                    ).normalizeCompressionState()
                }
                val baseline = appendBaseline
                if (appendedNode != null && baseline != null) {
                    try {
                        // A cancelled send must still know whether the attachment reference was committed.
                        withContext(NonCancellable) {
                            session.recordPersistedNodes(repository.appendMessageNode(updated, appendedNode, baseline))
                        }
                    } catch (error: Exception) {
                        session.rollbackUncommittedState(updated, previous)
                        throw error
                    }
                } else {
                    try {
                        persistConversationSnapshot(session, updated)
                    } catch (error: Exception) {
                        if (updated.messageNodes === previous.messageNodes &&
                            (updated.compressedSummary != previous.compressedSummary ||
                                updated.compressedSummaryStateJson != previous.compressedSummaryStateJson ||
                                updated.compressedMessageNodeIds != previous.compressedMessageNodeIds ||
                                updated.compressionUndoSnapshot != previous.compressionUndoSnapshot ||
                                updated.compressionTimeMode != previous.compressionTimeMode ||
                                updated.compressionTimeModeConfirmed != previous.compressionTimeModeConfirmed)
                        ) {
                            session.updateInitializedState { it.rollbackSummarySave(updated, previous) }
                        }
                        throw error
                    }
                    checkFilesDelete(session.state.value, previous)
                }
                updated
            }
        }
    }

    suspend fun persistConversation(conversationId: Uuid) {
        val session = sessionFor(conversationId)
        session.withRefSuspend {
            session.withPersistence {
                if (session.deleted) return@withPersistence
                session.initializeState {
                    loadPersistedConversation(session) ?: session.state.value
                }
                persistConversationSnapshot(session, session.state.value)
            }
        }
    }

    suspend fun updateStoredConversation(conversationId: Uuid, update: (Conversation) -> Conversation) {
        val session = sessionFor(conversationId)
        session.withRefSuspend {
            session.withPersistence {
                // An auxiliary request must not recreate a conversation deleted while it was running.
                if (session.deleted || !repository.existsConversationById(conversationId)) return@withPersistence
                session.initializeState { requireNotNull(loadPersistedConversation(session)) }
                val updated = session.updateState { update(it).normalizeCompressionState() }
                persistConversationSnapshot(session, updated)
            }
        }
    }

    suspend fun appendExternalMessage(
        conversationId: Uuid,
        assistant: Assistant,
        message: UIMessage,
        createIfMissing: Boolean = false,
        canAppend: suspend () -> Boolean,
    ): Boolean {
        val session = sessionFor(conversationId)
        return session.withRefSuspend {
            session.withPersistence {
                if (session.deleted) return@withPersistence false
                if (!createIfMissing && !repository.existsConversationById(conversationId)) return@withPersistence false
                session.initializeState {
                    loadPersistedConversation(session)
                        ?: newExternalConversation(conversationId, assistant)
                }
                if (session.isGenerating || !canAppend()) return@withPersistence false
                val updated = session.updateState { current ->
                    if (session.isGenerating || current.assistantId != assistant.id) current else current.copy(
                        messageNodes = current.messageNodes + message.toMessageNode(), updateAt = Instant.now(),
                    )
                }
                if (updated.messageNodes.none { it.messages.any { candidate -> candidate.id == message.id } }) return@withPersistence false
                persistConversationSnapshot(session, updated)
                true
            }
        }
    }

    internal suspend fun deleteOwnedConversation(id: Uuid, owner: String, preserve: suspend () -> Unit): Int {
        val session = sessionFor(id)
        return session.withRefSuspend {
            session.withPersistence {
                val count = repository.deleteOwnedConversation(id.toString(), owner, preserve)
                session.markDeleted()
                count
            }
        }
    }

    suspend fun deleteConversation(conversation: Conversation, deleteFiles: Boolean): Conversation {
        val session = sessionFor(conversation.id)
        return session.withRefSuspend {
            session.withPersistence {
                val snapshot = repository.getConversationById(conversation.id) ?: conversation
                repository.deleteConversation(snapshot, deleteFiles)
                session.markDeleted()
                snapshot
            }
        }
    }

    suspend fun restoreConversation(conversation: Conversation) {
        val session = sessionFor(conversation.id)
        session.withRefSuspend {
            session.withPersistence {
                if (repository.existsConversationById(conversation.id)) return@withPersistence
                val baseline = repository.insertConversation(conversation)
                session.restoreState(conversation, baseline)
            }
        }
    }

    suspend fun finishConversationDeletion(conversation: Conversation) {
        val session = sessionFor(conversation.id)
        session.withRefSuspend {
            session.withPersistence {
                if (!repository.existsConversationById(conversation.id)) {
                    filesManager.deleteChatFiles(conversation.files)
                }
            }
        }
    }

    internal suspend fun loadPersistedConversation(session: ConversationSession): Conversation? {
        val (conversation, baseline) = repository.getPersistedConversation(session.id) ?: return null
        session.recordPersistedNodes(baseline)
        return conversation
    }

    private suspend fun persistConversationSnapshot(session: ConversationSession, conversation: Conversation) {
        val exists = repository.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) return
        val baseline = if (exists) repository.updateConversation(conversation, session.persistedNodes())
        else repository.insertConversation(conversation)
        session.recordPersistedNodes(baseline)
    }

    private fun checkFilesDelete(newConversation: Conversation, oldConversation: Conversation) {
        if (newConversation.messageNodes === oldConversation.messageNodes) return
        val newFiles = newConversation.files
        val oldFiles = oldConversation.files
        val deletedFiles = oldFiles.filter { file ->
            newFiles.none { it == file }
        }
        if (deletedFiles.isNotEmpty()) {
            filesManager.deleteChatFiles(deletedFiles)
        }
    }

    suspend fun persistGeneration(conversationId: Uuid, expectedJob: Job) {
        val session = sessionFor(conversationId)
        session.withRefSuspend {
            session.withPersistence {
                if (!session.deleted && session.getJob() === expectedJob) {
                    persistConversationSnapshot(session, session.state.value)
                }
            }
        }
    }
}
