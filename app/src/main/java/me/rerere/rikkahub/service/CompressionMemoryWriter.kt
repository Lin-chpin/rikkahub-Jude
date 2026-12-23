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
) {
    // 同一助手的多个窗口共用长期记忆。串行提取及合并，不持有聊天或压缩锁。
    private val mutex = Mutex()

    suspend fun write(
        base: Conversation,
        original: Assistant,
        speakers: CompressionSpeakers,
        messages: List<UIMessage>,
        today: LocalDate,
        budget: Int,
    ) = mutex.withLock {
        val target = base.emergentMemoryTarget(original)
        val settings = store.settingsFlowRaw.first()
        val assistant = settings.getAssistantById(original.id) ?: return@withLock
        val enabled = assistant.copy(
            enableMemory = original.enableMemory && assistant.enableMemory,
            enableEmergentMemory = original.enableEmergentMemory && assistant.enableEmergentMemory,
        )
        if (!enabled.enableMemory && !enabled.enableEmergentMemory) return@withLock
        if (owner(base, assistant, target) == null) return@withLock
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
        val history = renderConversationCompressionMessages(
            messages.filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT },
            today, speakers, base.compressionTimeMode,
        )
        val blocks = compressionFactBlocks(history, budget, "", { estimateCompressionTokens(it.content) }, false)
        for (block in blocks) {
            for (candidate in workflow.extract(block, enabled, speakers)) {
                val current = store.settingsFlowRaw.first()
                val active = current.getAssistantById(original.id) ?: return@withLock
                val conversation = owner(base, active, target) ?: return@withLock
                if (candidate.kind == "long" && active.enableMemory) {
                    val scope = MemoryScope.assistant(active.id)
                    val existing = memories.getMemories(scope)
                    val old = existing.map { ComparedMemory(it.id.toString(), CompressionMemory("long", it.content)) }
                    workflow.merge(candidate, old) { id, value ->
                        val latest = store.settingsFlowRaw.first().getAssistantById(active.id)
                        if (latest?.enableMemory == true && owner(base, latest, target) != null) {
                            currentCoroutineContext().ensureActive()
                            memories.commitCompressionMemory(scope, existing, id?.toInt(), value.content)
                        }
                    }
                } else if (candidate.kind == "event" && active.enableEmergentMemory) {
                    val book = current.lorebooks.firstOrNull { it.emergentMemoryOwnerKey == target.ownerKey }
                    if (book != null && !current.effectiveBook(active, conversation, target, book)) continue
                    val old = book?.entries.orEmpty().filter { it.enabled }.map {
                        ComparedMemory(it.id.toString(), CompressionMemory("event", it.content, it.name, it.keywords))
                    }
                    workflow.merge(candidate, old) { id, value ->
                        val latest = owner(base, active, target) ?: return@merge
                        currentCoroutineContext().ensureActive()
                        // 新建会话书与挂接分属两个存储，不能在两步之间因提取超时留下未挂接的书。
                        withContext(NonCancellable) {
                            var created: Uuid? = null
                            store.update { snapshot ->
                                snapshot.commitEventMemory(latest, target, book, id, value) { created = it }
                            }
                            if (target.bindToConversationLorebooks && created != null) {
                                val stillPresent = owner(base, active, target) ?: return@withContext
                                bind(stillPresent, active, checkNotNull(created))
                            }
                        }
                    }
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
