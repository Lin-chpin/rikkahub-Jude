package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDate
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.tools.newEmergentMemoryEntry
import me.rerere.rikkahub.data.ai.transformers.resolveEffectiveLorebookIds
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import kotlin.uuid.Uuid

internal class CompressionMemoryWriter(
    private val store: SettingsStore,
    private val conversations: ConversationRepository,
    private val memories: MemoryRepository,
    private val providers: ProviderManager,
    private val appScope: CoroutineScope,
    private val bind: suspend (Conversation, Assistant, Uuid) -> Unit,
    private val unbind: suspend (Uuid, Uuid) -> Unit,
) {
    private val locks = Array(32) { Mutex() }

    // 同一助手共用长期记忆。摘要落盘前其他压缩不能拿尚未确认的记忆去重。
    suspend fun <T> withMemoryLock(assistantId: Uuid, block: suspend () -> T): T =
        locks[(assistantId.hashCode() and Int.MAX_VALUE) % locks.size].withLock { block() }

    suspend fun write(
        base: Conversation,
        original: Assistant,
        speakers: CompressionSpeakers,
        messages: List<UIMessage>,
        today: LocalDate,
        changes: MutableList<CompressionMemoryUndoChange>,
    ) {
        val history = renderConversationCompressionMessages(
            messages.filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT },
            today, speakers, base.compressionTimeMode,
            audioTranscriptResolver = { me.rerere.rikkahub.data.voice.AudioTranscriptCache.getTranscriptSync(null, it) },
        ).joinToString("\n\n")
        if (history.isBlank()) return
        planAndCommit(base, original, speakers, changes) { workflow, writable, old ->
            workflow.plan(history, writable, speakers, old)
        }
    }

    suspend fun writeExpiredEntries(
        base: Conversation,
        original: Assistant,
        speakers: CompressionSpeakers,
        expiredEntries: List<SummaryEntry>,
        changes: MutableList<CompressionMemoryUndoChange>,
    ) {
        if (base.compressionTimeMode != CompressionTimeMode.REAL_TIME || expiredEntries.isEmpty()) return
        planAndCommit(base, original, speakers, changes) { workflow, writable, old ->
            workflow.planExpiredEntries(expiredEntries, writable, speakers, old)
        }
    }

    private suspend fun planAndCommit(
        base: Conversation,
        original: Assistant,
        speakers: CompressionSpeakers,
        changes: MutableList<CompressionMemoryUndoChange>,
        planner: suspend (CompressionMemoryWorkflow, Assistant, List<ComparedMemory>) -> List<CompressionMemoryOperation>,
    ) {
        val target = base.emergentMemoryTarget(original)
        val settings = store.settingsFlowRaw.first()
        val assistant = settings.getAssistantById(original.id) ?: return
        val enabled = assistant.copy(
            enableMemory = original.enableMemory && assistant.enableMemory,
            enableEmergentMemory = original.enableEmergentMemory && assistant.enableEmergentMemory,
        )
        if (!enabled.enableMemory && !enabled.enableEmergentMemory) return
        val conversation = owner(base, assistant, target) ?: return
        val scope = MemoryScope.assistant(assistant.id)
        var longMemories = if (enabled.enableMemory) memories.getMemories(scope) else emptyList()
        var book = settings.lorebooks.firstOrNull { it.emergentMemoryOwnerKey == target.ownerKey }
        val writable = enabled.copy(enableEmergentMemory = enabled.enableEmergentMemory &&
            (book?.let { settings.effectiveBook(assistant, conversation, target, it) } != false))
        val old = longMemories.map { ComparedMemory(it.id.toString(), CompressionMemory("long", it.content)) } +
            book?.entries.orEmpty().filter { it.enabled && writable.enableEmergentMemory }.map {
                ComparedMemory(it.id.toString(), CompressionMemory("event", it.content, it.name, it.keywords))
            }
        val generator = CompressionTextGenerator(
            providers, settings, speakers, settings.findModelById(assistant.chatModelId ?: settings.chatModelId),
        )
        val workflow = CompressionMemoryWorkflow { prompt ->
            // 个别供应商同步读取响应体。仅隔离网络调用，超时后的响应没有任何写库路径。
            currentCoroutineContext().ensureActive()
            val request = appScope.async(Dispatchers.IO) { generator.generateRawPrompt(prompt) }
            try {
                request.await()
            } finally {
                request.cancel()
            }
        }
        for ((id, value) in planner(workflow, writable, old)) {
            val active = store.settingsFlowRaw.first().getAssistantById(original.id) ?: return
            val latest = owner(base, active, target) ?: return
            currentCoroutineContext().ensureActive()
            // 写入和采集撤销记录必须同时完成，即使调用方在持久化时超时。
            withContext<Unit>(NonCancellable) {
                when (value.kind) {
                    "long" -> {
                        if (!active.enableMemory) return@withContext
                        val committed = memories.commitCompressionMemory(scope, longMemories, id?.toInt(), value.content)
                            ?: return@withContext
                        val before = longMemories.firstOrNull { it.id == committed }?.content
                        changes += CompressionMemoryUndoChange.LongTerm(scope.ownerId, committed, before, value.content)
                        longMemories = longMemories.filterNot { it.id == committed } + AssistantMemory(committed, value.content)
                    }
                    "event" -> {
                        if (!active.enableEmergentMemory) return@withContext
                        val previous = book
                        var committedBook: Lorebook? = null
                        store.update { snapshot ->
                            val result = snapshot.commitEventMemory(latest, target, previous, id, value) {}
                            if (result !== snapshot) {
                                committedBook = result.lorebooks.first { it.emergentMemoryOwnerKey == target.ownerKey }
                            }
                            result
                        }
                        val committed = committedBook ?: return@withContext
                        val before = previous?.entries?.firstOrNull { it.id.toString() == id }
                        val after = if (id == null) committed.entries.last() else committed.entries.first { it.id.toString() == id }
                        val created = previous == null
                        val undo = CompressionMemoryUndoChange.Emergent(
                            committed.id, after.id, created,
                            active.id.takeIf { created && !target.isConversationScoped },
                            null,
                            before, after,
                            createdBookWithoutEntries = committed.copy(entries = emptyList()).takeIf { created },
                        )
                        changes += undo
                        book = committed
                        if (created && target.bindToConversationLorebooks) {
                            bind(latest, active, committed.id)
                            changes[changes.lastIndex] = undo.copy(boundToConversationId = latest.id)
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    suspend fun rollback(changes: List<CompressionMemoryUndoChange>) {
        // Keep later entries ahead of the book creation on retry if a write fails.
        for (change in changes.asReversed()) {
            when (change) {
                is CompressionMemoryUndoChange.LongTerm -> memories.rollbackCompressionMemory(change)
                is CompressionMemoryUndoChange.Emergent -> {
                    var removedBook = false
                    val conversationBindingsUnchanged = change.createdLorebook &&
                        conversations.getConversationIdsUsingLorebook(change.lorebookId) ==
                        setOfNotNull(change.boundToConversationId?.toString())
                    store.update { snapshot ->
                        snapshot.rollbackEventMemory(change, conversationBindingsUnchanged).let { (updated, removed) ->
                            removedBook = removed
                            updated
                        }
                    }
                    if (removedBook) change.boundToConversationId?.let { unbind(it, change.lorebookId) }
                }
            }
        }
    }

    private suspend fun owner(base: Conversation, assistant: Assistant, target: EmergentMemoryTarget) =
        conversations.getMemoryOwnerConversation(base.id)?.takeIf {
            it.assistantId == assistant.id && it.customSystemPrompt == base.customSystemPrompt &&
                it.emergentMemoryTarget(assistant).ownerKey == target.ownerKey &&
                assistant.allowConversationPromptInjection == target.bindToConversationLorebooks
        }
}

internal fun Settings.rollbackEventMemory(
    change: CompressionMemoryUndoChange.Emergent,
    conversationBindingsUnchanged: Boolean,
): Pair<Settings, Boolean> {
    // The book may have been removed before a previous attempt failed to unlink it.
    val book = lorebooks.firstOrNull { it.id == change.lorebookId } ?: return this to change.createdLorebook
    val entry = book.entries.firstOrNull { it.id == change.entryId }
    // Equality also protects edits to settings beyond the three model-written fields.
    if (entry != change.afterEntry) return this to false
    val entries = book.entries.mapNotNull { if (it.id == change.entryId) change.beforeEntry else it }
    val removed = change.createdLorebook && entries.isEmpty() && conversationBindingsUnchanged &&
        book.copy(entries = emptyList()) == change.createdBookWithoutEntries &&
        assistants.filter { book.id in it.lorebookIds }.mapTo(hashSetOf()) { it.id } == setOfNotNull(change.boundToAssistantId)
    return copy(
        lorebooks = lorebooks.mapNotNull {
            if (it.id != book.id) it else if (removed) null else it.copy(entries = entries)
        },
        assistants = if (!removed) assistants else assistants.map {
            if (it.id == change.boundToAssistantId) it.copy(lorebookIds = it.lorebookIds - book.id) else it
        },
    ) to removed
}

private fun Settings.effectiveBook(
    assistant: Assistant, conversation: Conversation, target: EmergentMemoryTarget, book: Lorebook,
) = book.id in resolveEffectiveLorebookIds(
    assistant, lorebooks, conversation.id, conversation.lorebookIds, target.isConversationScoped,
)

internal fun Settings.commitEventMemory(
    conversation: Conversation,
    target: EmergentMemoryTarget,
    expected: Lorebook?,
    id: String?,
    value: CompressionMemory,
    created: (Uuid) -> Unit,
): Settings {
    val assistant = getAssistantById(target.assistantId) ?: return this
    if (!assistant.enableEmergentMemory || assistant.id != conversation.assistantId ||
        conversation.id != target.conversationId || conversation.emergentMemoryTarget(assistant).ownerKey != target.ownerKey ||
        assistant.allowConversationPromptInjection != target.bindToConversationLorebooks
    ) return this
    val book = lorebooks.firstOrNull { it.emergentMemoryOwnerKey == target.ownerKey }
    if (book != expected || book != null && !effectiveBook(assistant, conversation, target, book)) return this
    if (book?.entries?.any { it.content.trim() == value.content } == true) return this
    if (id != null && book?.entries?.none { it.id.toString() == id && it.enabled } != false) return this
    val entry = newEmergentMemoryEntry(value.title, value.keywords, value.content)
    if (book == null) {
        val newBook = Lorebook(name = target.defaultLorebookName, entries = listOf(entry), emergentMemoryOwnerKey = target.ownerKey)
        created(newBook.id)
        return copy(
            lorebooks = lorebooks + newBook,
            assistants = if (target.isConversationScoped) assistants else assistants.map {
                if (it.id == assistant.id) it.copy(lorebookIds = it.lorebookIds + newBook.id) else it
            },
        )
    }
    val entries = if (id == null) book.entries + entry else book.entries.map {
        if (it.id.toString() != id) it else it.copy(name = value.title, content = value.content, keywords = value.keywords)
    }
    return copy(lorebooks = lorebooks.map { if (it.id == book.id) it.copy(entries = entries) else it })
}
