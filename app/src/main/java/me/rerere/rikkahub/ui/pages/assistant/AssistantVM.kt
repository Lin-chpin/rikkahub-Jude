package me.rerere.rikkahub.ui.pages.assistant

import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.MemoryScope
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.model.memoryScope
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.service.ChatService
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

class AssistantVM(
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val conversationRepo: ConversationRepository,
    private val filesManager: FilesManager,
    private val chatService: ChatService,
) : ViewModel() {
    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    private val memoryFlowCache = AssistantMemoryFlowCache(viewModelScope, memoryRepository::observeMemories)

    fun updateSettings(settings: Settings) {
        viewModelScope.launch {
            settingsStore.update(settings)
        }
    }

    fun updateAssistants(assistants: List<Assistant>) {
        viewModelScope.launch {
            settingsStore.update { it.copy(assistants = assistants) }
        }
    }

    fun updateAssistantTags(tags: List<Tag>) {
        viewModelScope.launch {
            settingsStore.update { it.copy(assistantTags = tags) }
        }
    }

    fun addAssistant(assistant: Assistant, lorebooks: List<Lorebook> = emptyList()) {
        viewModelScope.launch {
            val settings = settings.value
            settingsStore.update(
                settings.copy(
                    assistants = settings.assistants.plus(assistant),
                    lorebooks = settings.lorebooks + lorebooks,
                )
            )
        }
    }

    fun removeAssistant(assistant: Assistant) {
        viewModelScope.launch {
            var removed = false
            var referencePaths = emptyList<String>()
            withContext(NonCancellable) {
                settingsStore.update { current ->
                    val updated = current.withAssistantRemoved(assistant.id)
                    if (updated == null) current else {
                        removed = true
                        referencePaths = current.imageReferenceConfig.assistantRefs
                            .filter { it.assistantId == assistant.id.toString() }
                            .map { it.imagePath }
                        updated
                    }
                }
                referencePaths.forEach { filesManager.deleteImageReference(it) }
            }
            if (!removed) return@launch

            cleanupAssistantFiles(assistant)
            memoryRepository.deleteMemories(MemoryScope.assistant(assistant.id))
            conversationRepo.getConversationsOfAssistant(assistant.id).first().forEach { conversation ->
                chatService.deleteConversation(conversation)
            }
        }
    }

    private fun cleanupAssistantFiles(assistant: Assistant) {
        val uris = buildList {
            (assistant.avatar as? Avatar.Image)?.let { add(it.url.toUri()) }
            assistant.background?.let { add(it.toUri()) }
            assistant.voiceCallBackground?.let { add(it.toUri()) }
        }

        if (uris.isNotEmpty()) {
            filesManager.deleteChatFiles(uris)
        }
    }

    fun copyAssistant(assistant: Assistant) {
        viewModelScope.launch {
            val settings = settings.value
            val copiedAssistant = assistant.copy(
                id = kotlin.uuid.Uuid.random(),
                name = "${assistant.name} (Clone)",
                avatar = if(assistant.avatar is Avatar.Image) Avatar.Dummy else assistant.avatar,
            )
            settingsStore.update(
                settings.copy(
                    assistants = settings.assistants.plus(copiedAssistant)
                )
            )
        }
    }

    fun getMemories(assistant: Assistant): StateFlow<List<AssistantMemory>> =
        memoryFlowCache.get(assistant)
}

/**
 * Caches memory observation [StateFlow] instances by [MemoryScope] so LazyColumn item
 * recompositions during drag-and-drop do not recreate Room flows or re-subscribe queries.
 */
internal class AssistantMemoryFlowCache(
    private val scope: CoroutineScope,
    private val observeMemories: (MemoryScope) -> Flow<List<AssistantMemory>>,
) {
    private val flows = ConcurrentHashMap<String, StateFlow<List<AssistantMemory>>>()

    fun get(assistant: Assistant): StateFlow<List<AssistantMemory>> {
        val memoryScope = assistant.memoryScope
        return flows.getOrPut(memoryScope.ownerId) {
            observeMemories(memoryScope)
                .stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())
        }
    }
}

internal fun Settings.withAssistantRemoved(assistantId: Uuid): Settings? {
    val remainingAssistants = assistants.filter { it.id != assistantId }
    if (remainingAssistants.isEmpty() || remainingAssistants.size == assistants.size) return null

    return copy(
        assistantId = if (this.assistantId == assistantId) remainingAssistants.first().id else this.assistantId,
        assistants = remainingAssistants,
        imageReferenceConfig = imageReferenceConfig.copy(
            assistantRefs = imageReferenceConfig.assistantRefs.filterNot { it.assistantId == assistantId.toString() },
        ),
    )
}
