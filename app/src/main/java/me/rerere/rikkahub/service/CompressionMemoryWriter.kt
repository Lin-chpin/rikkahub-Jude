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
import me.rerere.ai.provider.ProviderManager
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

    suspend fun writeExpiredEntries(
        base: Conversation,
        original: Assistant,
        speakers: CompressionSpeakers,
        expiredEntries: List<SummaryEntry>,
        changes: MutableList<CompressionMemoryUndoChange>,
    ) {
        if (base.compressionTimeMode != CompressionTimeMode.REAL_TIME || expiredEntries.isEmpty()) return
        val target = base.emergentMemoryTarget(original)
        val settings = store.settingsFlowRaw.first()
        val assistant = checkNotNull(settings.getAssistantById(original.id))
        val enabled = assistant.copy(
            enableMemory = original.enableMemory && assistant.enableMemory,
            enableEmergentMemory = original.enableEmergentMemory && assistant.enableEmergentMemory,
        )
        check(enabled.enableMemory || enabled.enableEmergentMemory) { "Memory settings changed during compression" }
        val conversation = checkNotNull(owner(base, assistant, target)) { "Memory owner changed during compression" }
        val scope = MemoryScope.assistant(assistant.id)
        val longMemories = if (enabled.enableMemory) memories.getMemories(scope) else emptyList()
        val book = settings.lorebooks.firstOrNull { it.emergentMemoryOwnerKey == target.ownerKey }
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
        for ((id, value) in workflow.planExpiredEntries(expiredEntries, writable, speakers, old)) {
            val active = checkNotNull(store.settingsFlowRaw.first().getAssistantById(original.id))
            val latest = checkNotNull(owner(base, active, target)) { "Memory owner changed during compression" }
            currentCoroutineContext().ensureActive()
            // 写入和采集撤销记录必须同时完成，即使调用方在持久化时超时。
            withContext<Unit>(NonCancellable) {
                when (value.kind) {
                    "long" -> {
                        check(active.enableMemory) { "Long-term memory disabled during compression" }
                        val updateId = id?.toInt()
                        val expected = longMemories.firstOrNull { it.id == updateId }
                        commitLongMemory(expected, value.content, { memories.getMemories(scope) }) { current ->
                            memories.commitCompressionMemory(scope, current, updateId, value.content)
                        }?.let { committed ->
                            changes += CompressionMemoryUndoChange.LongTerm(scope.ownerId, committed, expected?.content, value.content)
                        }
                    }
                    "event" -> {
                        var previous: Lorebook? = null
                        var committedBook: Lorebook? = null
                        store.update { snapshot ->
                            previous = snapshot.lorebooks.firstOrNull { it.emergentMemoryOwnerKey == target.ownerKey }
                            val result = snapshot.commitEventMemory(latest, target, book, id, value)
                            if (result !== snapshot) {
                                committedBook = result.lorebooks.first { it.emergentMemoryOwnerKey == target.ownerKey }
                            } else {
                                check(previous?.entries?.any { it.enabled && it.content.trim() == value.content } == true) {
                                    "Event memory changed during compression"
                                }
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
                        if (created && target.bindToConversationLorebooks) {
                            bind(latest, active, committed.id)
                            check(owner(base, active, target)?.lorebookIds?.contains(committed.id) == true) {
                                "Memory binding changed during compression"
                            }
                            changes[changes.lastIndex] = undo.copy(boundToConversationId = latest.id)
                        }
                    }
                    else -> error("Unknown compression memory type")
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

// The DAO compares the whole snapshot atomically. Retry a racing unrelated edit, but never
// apply model output to a target the user changed or removed while generation was running.
internal suspend fun commitLongMemory(
    expected: AssistantMemory?,
    content: String,
    read: suspend () -> List<AssistantMemory>,
    commit: suspend (List<AssistantMemory>) -> Int?,
): Int? {
    repeat(2) {
        val current = read()
        if (current.any { it.content.trim() == content }) return null
        check(expected == null || expected in current) { "Long-term memory changed during compression" }
        commit(current)?.let { return it }
    }
    error("Long-term memory conflict during compression")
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
): Settings {
    val assistant = getAssistantById(target.assistantId) ?: return this
    if (!assistant.enableEmergentMemory || assistant.id != conversation.assistantId ||
        conversation.id != target.conversationId || conversation.emergentMemoryTarget(assistant).ownerKey != target.ownerKey ||
        assistant.allowConversationPromptInjection != target.bindToConversationLorebooks
    ) return this
    val book = lorebooks.firstOrNull { it.emergentMemoryOwnerKey == target.ownerKey }
    if (expected != null && expected.id != book?.id) return this
    if (book != null && !effectiveBook(assistant, conversation, target, book)) return this
    if (book?.entries?.any { it.enabled && it.content.trim() == value.content } == true) return this
    if (id != null) {
        val original = expected?.entries?.firstOrNull { it.id.toString() == id && it.enabled } ?: return this
        if (book == null || original !in book.entries) return this
    }
    val entry = newEmergentMemoryEntry(value.title, value.keywords, value.content)
    if (book == null) {
        val newBook = Lorebook(name = target.defaultLorebookName, entries = listOf(entry), emergentMemoryOwnerKey = target.ownerKey)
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
