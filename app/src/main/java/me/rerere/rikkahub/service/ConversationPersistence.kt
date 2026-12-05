package me.rerere.rikkahub.service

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
import java.time.Instant
import kotlin.uuid.Uuid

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
                var onlyAppend = false
                val updated = session.updateState { current ->
                    previous = current
                    val base = update(current)
                    // Streaming can change live nodes before the next full save. Only append to a known durable prefix.
                    onlyAppend = appendedNode != null && base.messageNodes === current.messageNodes &&
                        session.hasPersistedNodes(current)
                    if (appendedNode == null) base.normalizeCompressionState() else base.copy(
                        messageNodes = base.messageNodes + appendedNode,
                        updateAt = Instant.now(),
                    ).normalizeCompressionState()
                }
                if (appendedNode != null && onlyAppend) {
                    try {
                        // A cancelled send must still know whether the attachment reference was committed.
                        withContext(NonCancellable) {
                            repository.appendMessageNode(updated, appendedNode)
                            session.recordPersistedNodes(updated)
                        }
                    } catch (error: Exception) {
                        session.rollbackAppend(updated, previous)
                        throw error
                    }
                } else {
                    persistConversationSnapshot(session, updated)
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
                        ?: Conversation.ofId(conversationId, assistant.id).copy(title = assistant.name.ifBlank { "AI" })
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
                repository.insertConversation(conversation)
                session.restoreState(conversation)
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

    private suspend fun loadPersistedConversation(session: ConversationSession): Conversation? =
        repository.getConversationById(session.id)?.also(session::recordPersistedNodes)

    private suspend fun persistConversationSnapshot(session: ConversationSession, conversation: Conversation) {
        val exists = repository.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) return
        if (exists) repository.updateConversation(conversation)
        else repository.insertConversation(conversation)
        session.recordPersistedNodes(conversation)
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
