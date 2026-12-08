package me.rerere.rikkahub.ui.pages.assistant.detail

import android.util.Log
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.withAssistantUpdate
import me.rerere.rikkahub.data.datastore.withAssistantSystemPromptUpdate
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.model.MemoryScope
import me.rerere.rikkahub.data.repository.AssistantAlbumRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import kotlin.uuid.Uuid

private const val TAG = "AssistantDetailVM"

class AssistantDetailVM(
    private val id: String,
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    assistantAlbumRepository: AssistantAlbumRepository,
) : ViewModel() {
    private val assistantId = Uuid.parse(id)
    private val systemPromptUpdateMutex = Mutex()

    val albumCount: StateFlow<Int?> = assistantAlbumRepository.observeImages(assistantId)
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _skills = MutableStateFlow<List<SkillMetadata>>(emptyList())
    val skills = _skills.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _skills.value = skillManager.listSkills()
        }
    }

    val settings: StateFlow<Settings> =
        settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    val mcpServerConfigs = settingsStore
        .settingsFlow.map { settings ->
            settings.mcpServers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val assistant: StateFlow<Assistant> = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistants.find { it.id == assistantId } ?: Assistant()
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = Assistant()
        )

    // 本地记忆工具记录统一使用助手级作用域，与会话/全局开关无关。
    val memories = assistant.flatMapLatest { currentAssistant ->
        memoryRepository.observeMemories(MemoryScope.assistant(currentAssistant.id))
    }
        .stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val providers = settingsStore
        .settingsFlow
        .map { settings ->
            settings.providers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val tags = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistantTags
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    fun updateTags(tagIds: List<Uuid>, tags: List<Tag>) {
        viewModelScope.launch {
            val settings = settings.value
            settingsStore.update(
                settings = settings.copy(
                    assistantTags = tags
                )
            )
            val baseline = assistant.value
            update(baseline.copy(tags = tagIds.toList()), baseline)
            Log.d(TAG, "updateTags: ${tagIds.joinToString(",")}")
            cleanupUnusedTags()
        }
    }

    fun cleanupUnusedTags() {
        viewModelScope.launch {
            val settings = settings.value
            val validTagIds = settings.assistantTags.map { it.id }.toSet()

            // 清理 assistant 中的无效 tag id
            val cleanedAssistants = settings.assistants.map { assistant ->
                val validTags = assistant.tags.filter { tagId ->
                    validTagIds.contains(tagId)
                }
                if (validTags.size != assistant.tags.size) {
                    assistant.copy(tags = validTags)
                } else {
                    assistant
                }
            }

            // 获取清理后的 assistant 中使用的 tag id
            val usedTagIds = cleanedAssistants.flatMap { it.tags }.toSet()

            // 清理未使用的 tags
            val cleanedTags = settings.assistantTags.filter { tag ->
                usedTagIds.contains(tag.id)
            }

            // 检查是否需要更新
            val needUpdateAssistants = cleanedAssistants != settings.assistants
            val needUpdateTags = cleanedTags.size != settings.assistantTags.size

            if (needUpdateAssistants || needUpdateTags) {
                settingsStore.update(
                    settings = settings.copy(
                        assistants = cleanedAssistants,
                        assistantTags = cleanedTags
                    )
                )
            }
        }
    }

    fun update(assistant: Assistant, baseline: Assistant) {
        viewModelScope.launch {
            var previous: Assistant? = null
            settingsStore.update { latest ->
                previous = latest.assistants.firstOrNull { it.id == assistant.id }
                latest.withAssistantUpdate(assistant, baseline)
            }
            val committed = settingsStore.settingsFlowRaw.first()
            val referenced = buildSet {
                (committed.displaySetting.userAvatar as? Avatar.Image)?.let { add(it.url) }
                committed.assistants.forEach { item ->
                    (item.avatar as? Avatar.Image)?.let { add(it.url) }
                    item.background?.let(::add)
                    item.voiceCallBackground?.let(::add)
                }
            }
            previous?.let { old ->
                val files = setOfNotNull((old.avatar as? Avatar.Image)?.url, old.background, old.voiceCallBackground)
                filesManager.deleteChatFiles(files.filterNot { it in referenced }.map { it.toUri() })
            }
        }
    }

    suspend fun saveAssistantSystemPrompt(systemPrompt: String) {
        persistAssistantSystemPrompt(systemPrompt)
    }

    private suspend fun persistAssistantSystemPrompt(systemPrompt: String) {
        withContext(NonCancellable) {
            systemPromptUpdateMutex.withLock {
                settingsStore.update { latest ->
                    latest.withAssistantSystemPromptUpdate(assistantId, systemPrompt)
                }
            }
        }
    }

    fun addMemory(memory: AssistantMemory) {
        viewModelScope.launch {
            memoryRepository.addMemory(
                scope = MemoryScope.assistant(assistant.value.id),
                content = memory.content
            )
        }
    }

    fun updateMemory(memory: AssistantMemory) {
        viewModelScope.launch {
            memoryRepository.updateMemory(
                MemoryScope.assistant(assistant.value.id),
                memory.id,
                memory.content,
            )
        }
    }

    fun deleteMemory(memory: AssistantMemory) {
        viewModelScope.launch {
            memoryRepository.deleteMemory(MemoryScope.assistant(assistant.value.id), memory.id)
        }
    }

}
