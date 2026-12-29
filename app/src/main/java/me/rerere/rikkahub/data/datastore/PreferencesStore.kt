package me.rerere.rikkahub.data.datastore

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataMigration
import androidx.datastore.core.IOException
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_COMPRESS_PROMPT
import me.rerere.rikkahub.data.datastore.migration.VoiceWorldbookMigration
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.LEARNING_MODE_PROMPT
import me.rerere.asr.ASRProviderSetting
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV1Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV2Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV3Migration
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.data.model.normalizeStickerGroups
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.LorebookFolder
import me.rerere.rikkahub.data.model.ModeInjectionFolder
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.toMutableStateFlow
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.usagetracker.UsageReminderConfig
import me.rerere.usagetracker.UsageReminderState
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import kotlin.uuid.Uuid

private const val TAG = "PreferencesStore"

private val Context.settingsStore by preferencesDataStore(
    name = "settings",
    produceMigrations = { context ->
        listOf(
            PreferenceStoreV1Migration(),
            PreferenceStoreV2Migration(),
            PreferenceStoreV3Migration(),
            AssistantChatStyleMigration,
            AssistantStickerMigration,
            VoiceWorldbookMigration,
        )
    }
)

class SettingsStore(
    private val context: Context,
    scope: AppScope,
) : KoinComponent {
    companion object {
        // 版本号
        val VERSION = intPreferencesKey("data_version")

        // UI设置
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val THEME_ID = stringPreferencesKey("theme_id")
        val LIQUID_GLASS_OPACITY = intPreferencesKey("liquid_glass_opacity")
        val LIQUID_GLASS_ENABLED = booleanPreferencesKey("liquid_glass_enabled")
        val LIQUID_GLASS_TEXT_PROTECTION = booleanPreferencesKey("liquid_glass_text_protection")
        val LIQUID_GLASS_BLUR = intPreferencesKey("liquid_glass_blur")
        val LIQUID_GLASS_WORKSPACE_OPACITY = intPreferencesKey("liquid_glass_workspace_opacity")
        val LIQUID_GLASS_WORKSPACE_BLUR = intPreferencesKey("liquid_glass_workspace_blur")
        val CUSTOM_THEMES = stringPreferencesKey("custom_themes")
        val DISPLAY_SETTING = stringPreferencesKey("display_setting")
        val DEVELOPER_MODE = booleanPreferencesKey("developer_mode")
        val SEND_SESSION_ID_FOR_API_KEY = booleanPreferencesKey("send_session_id_for_api_key")

        // 模型选择
        val ENABLE_WEB_SEARCH = booleanPreferencesKey("enable_web_search")
        val FAVORITE_MODELS = stringPreferencesKey("favorite_models")
        val SELECT_MODEL = stringPreferencesKey("chat_model")
        val TITLE_MODEL = stringPreferencesKey("title_model")
        val TRANSLATE_MODEL = stringPreferencesKey("translate_model")
        val SUGGESTION_MODEL = stringPreferencesKey("suggestion_model")
        val IMAGE_GENERATION_MODEL = stringPreferencesKey("image_generation_model")
        val IMAGE_REFERENCE_CONFIG = stringPreferencesKey("image_reference_config")
        val STICKERS = stringPreferencesKey("stickers")
        val STICKER_GROUPS = stringPreferencesKey("sticker_groups")
        val STICKERS_ENABLED = booleanPreferencesKey("stickers_enabled")
        val IMAGE_GENERATION_OPENAI_CONFIG = stringPreferencesKey("image_generation_openai_config")
        val TITLE_PROMPT = stringPreferencesKey("title_prompt")
        val TRANSLATION_PROMPT = stringPreferencesKey("translation_prompt")
        val TRANSLATE_THINKING_BUDGET = intPreferencesKey("translate_thinking_budget")
        val SUGGESTION_PROMPT = stringPreferencesKey("suggestion_prompt")
        val OCR_MODEL = stringPreferencesKey("ocr_model")
        val OCR_PROMPT = stringPreferencesKey("ocr_prompt")
        val OCR_OPENAI_CONFIG = stringPreferencesKey("ocr_openai_config")
        val COMPRESS_MODEL = stringPreferencesKey("compress_model")
        val COMPRESS_PROMPT = stringPreferencesKey("compress_prompt")
        val ELEVENLABS_VOICE_DIRECTOR_PROMPT = stringPreferencesKey("elevenlabs_voice_director_prompt")
        val COMPRESS_OPENAI_CONFIG = stringPreferencesKey("compress_openai_config")
        val MCP_TOOL_SEMANTIC_CONFIG = stringPreferencesKey("mcp_tool_embedding_config")
        val VOICE_CALL_AUDIO_TAG_CONFIG = stringPreferencesKey("voice_call_audio_tag_config")
        val VOICE_CALL_AUDIO_TAG_MODEL = stringPreferencesKey("voice_call_audio_tag_model")
        val ASR_CUSTOM_VOCABULARY = stringPreferencesKey("asr_custom_vocabulary")

        // 提供商
        val PROVIDERS = stringPreferencesKey("providers")

        // 助手
        val SELECT_ASSISTANT = stringPreferencesKey("select_assistant")
        val ASSISTANTS = stringPreferencesKey("assistants")
        val ASSISTANT_TAGS = stringPreferencesKey("assistant_tags")

        // 搜索
        val SEARCH_SERVICES = stringPreferencesKey("search_services")
        val SEARCH_COMMON = stringPreferencesKey("search_common")
        val SEARCH_SELECTED = intPreferencesKey("search_selected")

        // MCP
        val MCP_SERVERS = stringPreferencesKey("mcp_servers")
        val MCP_TOOL_LOADING_POLICY = stringPreferencesKey("mcp_tool_loading_policy")

        // WebDAV
        val WEBDAV_CONFIG = stringPreferencesKey("webdav_config")

        // S3
        val S3_CONFIG = stringPreferencesKey("s3_config")

        // TTS
        val TTS_PROVIDERS = stringPreferencesKey("tts_providers")
        val SELECTED_TTS_PROVIDER = stringPreferencesKey("selected_tts_provider")

        // ASR
        val ASR_PROVIDERS = stringPreferencesKey("asr_providers")
        val SELECTED_ASR_PROVIDER = stringPreferencesKey("selected_asr_provider")

        // 提示词注入
        val MODE_INJECTIONS = stringPreferencesKey("mode_injections")
        val MODE_INJECTION_FOLDERS = stringPreferencesKey("mode_injection_folders")
        val LOREBOOKS = stringPreferencesKey("lorebooks")
        val LOREBOOK_FOLDERS = stringPreferencesKey("lorebook_folders")
        val QUICK_MESSAGES = stringPreferencesKey("quick_messages")

        // 备份提醒
        val BACKUP_REMINDER_CONFIG = stringPreferencesKey("backup_reminder_config")

        // 统计
        val LAUNCH_COUNT = intPreferencesKey("launch_count")
        val USAGE_REMINDER_CONFIG = stringPreferencesKey("usage_reminder_config")
        val USAGE_REMINDER_STATE = stringPreferencesKey("usage_reminder_state")

        // 赞助提醒
        val SPONSOR_ALERT_DISMISSED_AT = intPreferencesKey("sponsor_alert_dismissed_at")

        suspend fun restoreBeforeInitialization(context: Context, settings: Settings) {
            require(!settings.init) { "Cannot restore uninitialized settings" }
            persistImportedSettings(context, settings)
        }
    }

    private val dataStore = context.settingsStore
    private val snapshotCache = SettingsSnapshotCache(::readSettings)

    private fun readSettings(preferences: Preferences): Settings {
        val decodedModeInjectionFolders = decodeModeInjectionFolders(preferences[MODE_INJECTION_FOLDERS])
        decodedModeInjectionFolders.error?.let { error ->
            Log.w(TAG, "Unable to decode mode injection folders; preserving stored associations", error)
        }
        return Settings(
                enableWebSearch = preferences[ENABLE_WEB_SEARCH] == true,
                sendSessionIdForApiKey = preferences[SEND_SESSION_ID_FOR_API_KEY] ?: false,
                favoriteModels = preferences[FAVORITE_MODELS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                chatModelId = preferences[SELECT_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                titleModelId = preferences[TITLE_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                translateModeId = preferences[TRANSLATE_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                suggestionModelId = preferences[SUGGESTION_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                imageGenerationModelId = preferences[IMAGE_GENERATION_MODEL]?.let { Uuid.parse(it) } ?: Uuid.random(),
                stickers = preferences[STICKERS]?.let { JsonInstant.decodeFromString<List<Sticker>>(it) }.orEmpty(),
                stickerGroups = normalizeStickerGroups(
                    preferences[STICKER_GROUPS]?.let { JsonInstant.decodeFromString<List<String>>(it) }.orEmpty(),
                ),
                imageReferenceConfig = preferences[IMAGE_REFERENCE_CONFIG]?.let {
                    JsonInstant.decodeFromString<ImageReferenceConfig>(it)
                } ?: ImageReferenceConfig(),
                imageGenerationOpenAIConfig = preferences[IMAGE_GENERATION_OPENAI_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: ImageGenerationOpenAIConfig(),
                titlePrompt = preferences[TITLE_PROMPT] ?: DEFAULT_TITLE_PROMPT,
                translatePrompt = preferences[TRANSLATION_PROMPT] ?: DEFAULT_TRANSLATION_PROMPT,
                translateThinkingBudget = preferences[TRANSLATE_THINKING_BUDGET] ?: 0,
                suggestionPrompt = preferences[SUGGESTION_PROMPT] ?: DEFAULT_SUGGESTION_PROMPT,
                ocrModelId = preferences[OCR_MODEL]?.let { Uuid.parse(it) },
                ocrPrompt = preferences[OCR_PROMPT] ?: DEFAULT_OCR_PROMPT,
                ocrOpenAIConfig = preferences[OCR_OPENAI_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: OcrOpenAIConfig(),
                compressModelId = preferences[COMPRESS_MODEL]?.let { Uuid.parse(it) },
                compressPrompt = preferences[COMPRESS_PROMPT] ?: DEFAULT_COMPRESS_PROMPT,
                compressOpenAIConfig = preferences[COMPRESS_OPENAI_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: CompressOpenAIConfig(),
                mcpToolSemanticConfig = preferences[MCP_TOOL_SEMANTIC_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: McpToolSemanticConfig(),
                assistantId = preferences[SELECT_ASSISTANT]?.let { Uuid.parse(it) }
                    ?: DEFAULT_ASSISTANT_ID,
                assistantTags = preferences[ASSISTANT_TAGS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                providers = JsonInstant.decodeFromString(preferences[PROVIDERS] ?: "[]"),
                assistants = JsonInstant.decodeFromString(preferences[ASSISTANTS] ?: "[]"),
                dynamicColor = preferences[DYNAMIC_COLOR] != false,
                themeId = (preferences[THEME_ID] ?: PresetThemes[0].id).let { if (it == "liquid-glass") "ocean" else it },
                liquidGlassEnabled = preferences[LIQUID_GLASS_ENABLED] ?: (preferences[THEME_ID] == "liquid-glass"),
                liquidGlassTextProtection = preferences[LIQUID_GLASS_TEXT_PROTECTION] ?: false,
                liquidGlassOpacity = (preferences[LIQUID_GLASS_OPACITY] ?: 20).coerceIn(0, 100),
                liquidGlassBlur = (preferences[LIQUID_GLASS_BLUR] ?: 24).coerceIn(0, 60),
                liquidGlassWorkspaceOpacity = (preferences[LIQUID_GLASS_WORKSPACE_OPACITY] ?: preferences[LIQUID_GLASS_OPACITY] ?: 20).coerceIn(0, 100),
                liquidGlassWorkspaceBlur = (preferences[LIQUID_GLASS_WORKSPACE_BLUR] ?: preferences[LIQUID_GLASS_BLUR] ?: 24).coerceIn(0, 60),
                customThemes = preferences[CUSTOM_THEMES]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                developerMode = preferences[DEVELOPER_MODE] == true,
                displaySetting = JsonInstant.decodeFromString(preferences[DISPLAY_SETTING] ?: "{}"),
                searchServices = preferences[SEARCH_SERVICES]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: listOf(SearchServiceOptions.DEFAULT),
                searchCommonOptions = preferences[SEARCH_COMMON]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: SearchCommonOptions(),
                searchServiceSelected = preferences[SEARCH_SELECTED] ?: 0,
                mcpServers = preferences[MCP_SERVERS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                mcpToolLoadingPolicy = preferences[MCP_TOOL_LOADING_POLICY]
                    ?.let { stored -> McpToolLoadingPolicy.entries.firstOrNull { it.name == stored } }
                    ?: McpToolLoadingPolicy.ALWAYS_FULL,
                webDavConfig = preferences[WEBDAV_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: WebDavConfig(),
                s3Config = preferences[S3_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: S3Config(),
                ttsProviders = preferences[TTS_PROVIDERS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                selectedTTSProviderId = preferences[SELECTED_TTS_PROVIDER]?.let { Uuid.parse(it) }
                    ?: DEFAULT_SYSTEM_TTS_ID,
                asrProviders = preferences[ASR_PROVIDERS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                selectedASRProviderId = preferences[SELECTED_ASR_PROVIDER]?.let { Uuid.parse(it) },
                modeInjections = preferences[MODE_INJECTIONS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                modeInjectionFolders = decodedModeInjectionFolders.folders,
                modeInjectionFoldersDecodeFailed = decodedModeInjectionFolders.error != null,
                lorebooks = preferences[LOREBOOKS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                lorebookFolders = preferences[LOREBOOK_FOLDERS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                quickMessages = preferences[QUICK_MESSAGES]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                backupReminderConfig = preferences[BACKUP_REMINDER_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: BackupReminderConfig(),
                launchCount = preferences[LAUNCH_COUNT] ?: 0,
                usageReminderConfig = preferences[USAGE_REMINDER_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: UsageReminderConfig(),
                usageReminderState = preferences[USAGE_REMINDER_STATE]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: UsageReminderState(),
                sponsorAlertDismissedAt = preferences[SPONSOR_ALERT_DISMISSED_AT] ?: 0,
            ).let {
            var providers = it.providers.ifEmpty { DEFAULT_PROVIDERS }.toMutableList()
            DEFAULT_PROVIDERS.forEach { defaultProvider ->
                if (providers.none { it.id == defaultProvider.id }) {
                    providers.add(defaultProvider.copyProvider())
                }
            }
            providers = providers.map { provider ->
                val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
                if (defaultProvider != null) {
                    provider.copyProvider(
                        builtIn = defaultProvider.builtIn,
                        description = defaultProvider.description,
                        shortDescription = defaultProvider.shortDescription,
                    )
                } else provider
            }.toMutableList()
            val assistants = it.assistants.ifEmpty { DEFAULT_ASSISTANTS }.toMutableList()
            val ttsProviders = it.ttsProviders.ifEmpty { DEFAULT_TTS_PROVIDERS }.toMutableList()
            DEFAULT_TTS_PROVIDERS.forEach { defaultTTSProvider ->
                if (ttsProviders.none { provider -> provider.id == defaultTTSProvider.id }) {
                    ttsProviders.add(defaultTTSProvider.copyProvider())
                }
            }
            val ttsSelection = resolveTtsProviderSelection(
                providers = ttsProviders,
                selectedProviderId = it.selectedTTSProviderId,
            )
            it.copy(
                providers = providers,
                assistants = assistants,
                ttsProviders = ttsSelection.providers,
                selectedTTSProviderId = ttsSelection.selectedProviderId ?: DEFAULT_SYSTEM_TTS_ID,
            )
        }
        .let { settings ->
            // 去重并清理无效引用
            val validMcpServerIds = settings.mcpServers.map { it.id }.toSet()
            val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
            val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
            val modeInjectionFolders = settings.modeInjectionFolders.distinctBy { it.id }
            val validModeInjectionFolderIds = modeInjectionFolders.map { it.id }.toSet()
            val lorebookFolders = settings.lorebookFolders.distinctBy { it.id }
            val validLorebookFolderIds = lorebookFolders.map { it.id }.toSet()
            val validQuickMessageIds = settings.quickMessages.map { it.id }.toSet()
            val asrProviders = settings.asrProviders.distinctBy { it.id }
            settings.copy(
                providers = settings.providers.distinctBy { it.id }.map { provider ->
                    when (provider) {
                        is ProviderSetting.OpenAI -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Google -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Claude -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )
                    }
                },
                assistants = settings.assistants.distinctBy { it.id }.map { assistant ->
                    assistant.copy(
                        // 过滤掉不存在的 MCP 服务器 ID
                        mcpServers = assistant.mcpServers.filter { serverId ->
                            serverId in validMcpServerIds
                        }.toSet(),
                        // 过滤掉不存在的模式注入 ID
                        modeInjectionIds = assistant.modeInjectionIds.filter { id ->
                            id in validModeInjectionIds
                        }.toSet(),
                        // 过滤掉不存在的 Lorebook ID
                        lorebookIds = assistant.lorebookIds.filter { id ->
                            id in validLorebookIds
                        }.toSet(),
                        // 过滤掉不存在的快捷消息 ID
                        quickMessageIds = assistant.quickMessageIds.filter { id ->
                            id in validQuickMessageIds
                        }.toSet()
                    )
                },
                ttsProviders = settings.ttsProviders.distinctBy { it.id },
                asrProviders = asrProviders,
                selectedASRProviderId = settings.selectedASRProviderId
                    ?.takeIf { id -> asrProviders.any { provider -> provider.id == id } }
                    ?: asrProviders.firstOrNull()?.id,
                favoriteModels = settings.favoriteModels.filter { uuid ->
                    settings.providers.flatMap { it.models }.any { it.id == uuid }
                },
                modeInjections = normalizeModeInjectionAssignments(
                    injections = settings.modeInjections,
                    validFolderIds = validModeInjectionFolderIds,
                    preserveUnknownFolderIds = settings.modeInjectionFoldersDecodeFailed,
                ),
                modeInjectionFolders = modeInjectionFolders,
                lorebooks = settings.lorebooks.distinctBy { it.id }.map { book ->
                    book.copy(folderId = book.folderId?.takeIf { it in validLorebookFolderIds })
                },
                lorebookFolders = lorebookFolders,
                quickMessages = settings.quickMessages.distinctBy { it.id },
            )
        }.restoreManualContextWindows(preferences)
    }
    // Cleanup cannot use the UI fallback: a read failure would make live owners look deleted.
    internal suspend fun cleanupSnapshot(): Settings = checkedSnapshot(dataStore.data.first())

    // Hold settings writes while the Room writer verifies references and unlinks files.
    internal suspend fun <T : Any> withCleanupSnapshot(block: suspend (Settings) -> T): T =
        withSettingsSnapshot(::checkedSnapshot, block)

    internal suspend fun <T : Any> withCurrentSettings(block: suspend (Settings) -> T): T =
        withSettingsSnapshot(snapshotCache::read, block)

    private suspend fun <T : Any> withSettingsSnapshot(
        read: suspend (Preferences) -> Settings,
        block: suspend (Settings) -> T,
    ): T {
        var result: T? = null
        dataStore.updateData { current ->
            result = block(read(current))
            current
        }
        return checkNotNull(result)
    }

    private suspend fun checkedSnapshot(preferences: Preferences): Settings {
        val assistants = JsonInstant.decodeFromString<List<Assistant>>(checkNotNull(preferences[ASSISTANTS]))
        check(assistants.isNotEmpty())
        return snapshotCache.read(preferences)
    }

    val settingsFlowRaw = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map(snapshotCache::read)
        .onEach {
            get<PebbleEngine>().templateCache.invalidateAll()
        }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    val settingsFlow = settingsFlowRaw
        .map { it.withUpdateBaseline() }
        .flowOn(Dispatchers.Default)
        .distinctUntilChanged()
        .toMutableStateFlow(scope, Settings.dummy())

    suspend fun update(settings: Settings) {
        update { settings }
    }

    suspend fun update(fn: (Settings) -> Settings) {
        dataStore.edit { preferences ->
            val current = snapshotCache.read(preferences)
            val requested = fn(current.withUpdateBaseline())
            if (requested.init) {
                Log.w(TAG, "Cannot update dummy settings")
            } else {
                val merged = mergeSettingsUpdate(current, requested)
                persistSettings(preferences, merged.keepManualContextWindowsFrom(current))
            }
        }
    }

    internal suspend fun deleteStickerCacheIfUnlisted(url: String, delete: suspend () -> Unit) {
        // Use the transaction's actual settings. A failed read must keep the cached file.
        dataStore.edit { preferences ->
            val settings = snapshotCache.read(preferences)
            if (!settings.init && settings.stickers.none { it.url == url }) delete()
        }
    }

    internal suspend fun replaceImportedSettings(settings: Settings) {
        require(!settings.init) { "Cannot restore uninitialized settings" }
        persistImportedSettings(context, settings)
    }

    suspend fun updateAssistant(assistantId: Uuid) {
        dataStore.edit { preferences ->
            preferences[SELECT_ASSISTANT] = assistantId.toString()
        }
    }

    suspend fun incrementLaunchCount(): Int = dataStore.edit { preferences ->
        preferences[LAUNCH_COUNT] = (preferences[LAUNCH_COUNT] ?: 0) + 1
    }[LAUNCH_COUNT] ?: 0

    suspend fun updateAssistantModel(assistantId: Uuid, modelId: Uuid) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(chatModelId = modelId)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun toggleAssistantChatThinkingAndToolCards(assistantId: Uuid) {
        update { settings -> settings.toggleAssistantChatThinkingAndToolCards(assistantId) }
    }

    suspend fun updateAssistantReasoningLevel(assistantId: Uuid, reasoningLevel: ReasoningLevel) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(reasoningLevel = reasoningLevel)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantMcpServers(assistantId: Uuid, mcpServers: Set<Uuid>) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(mcpServers = mcpServers)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantInjections(
        assistantId: Uuid,
        modeInjectionIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
        quickMessageIds: Set<Uuid> = emptySet(),
    ) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(
                            modeInjectionIds = modeInjectionIds,
                            lorebookIds = lorebookIds,
                            quickMessageIds = quickMessageIds,
                        )
                    } else {
                        assistant
                    }
                }
            )
        }
    }
}

private suspend fun persistImportedSettings(context: Context, settings: Settings) =
    withContext(NonCancellable + Dispatchers.IO) {
        var removedPaths = emptyList<String>()
        context.settingsStore.edit { preferences ->
            val localConfig = preferences[SettingsStore.IMAGE_REFERENCE_CONFIG]?.let {
                JsonInstant.decodeFromString<ImageReferenceConfig>(it)
            } ?: ImageReferenceConfig()
            val importedAssistants = settings.assistants.mapTo(mutableSetOf()) { it.id.toString() }
            val (retained, removed) = localConfig.assistantRefs.partition { it.assistantId in importedAssistants }
            removedPaths = removed.map { it.imagePath }
            persistSettings(preferences, settings.copy(imageReferenceConfig = localConfig.copy(assistantRefs = retained)))
        }
        removedPaths.forEach { FilesManager.deleteImageReferenceFile(context, it) }
    }

// 旧开关本身就是迁移标记。首次加载和后续恢复旧备份都要原子地更新这两个键。
internal object AssistantChatStyleMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData[SettingsStore.DISPLAY_SETTING]?.let {
            JsonInstant.decodeFromString<DisplaySetting>(it).imessageChatStyle
        } == true

    override suspend fun migrate(currentData: Preferences): Preferences {
        val display = JsonInstant.decodeFromString<DisplaySetting>(currentData[SettingsStore.DISPLAY_SETTING] ?: "{}")
        if (!display.imessageChatStyle) return currentData
        val assistants = JsonInstant.decodeFromString<List<Assistant>>(currentData[SettingsStore.ASSISTANTS] ?: "[]")
        return currentData.toMutablePreferences().apply {
            writeChatStyleSettings(display, assistants)
        }
    }

    override suspend fun cleanUp() = Unit
}

private fun MutablePreferences.writeChatStyleSettings(display: DisplaySetting, assistants: List<Assistant>) {
    val migrated = if (display.imessageChatStyle) {
        assistants.ifEmpty { DEFAULT_ASSISTANTS }.map { it.copy(imessageChatStyle = true) }
    } else assistants
    this[SettingsStore.DISPLAY_SETTING] = JsonInstant.encodeToString(display.copy(imessageChatStyle = false))
    this[SettingsStore.ASSISTANTS] = JsonInstant.encodeToString(migrated)
}

// 旧全局开关仅对升级时已有的助手生效。写入助手列表和移除旧键须在同一事务完成。
internal object AssistantStickerMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences) = currentData[SettingsStore.STICKERS_ENABLED] != null

    override suspend fun migrate(currentData: Preferences): Preferences = currentData.toMutablePreferences().apply {
        if (remove(SettingsStore.STICKERS_ENABLED) == true) {
            val assistants = JsonInstant.decodeFromString<List<Assistant>>(this[SettingsStore.ASSISTANTS] ?: "[]")
            this[SettingsStore.ASSISTANTS] = JsonInstant.encodeToString(assistants.withLegacyStickerAccess(true))
        }
    }

    override suspend fun cleanUp() = Unit
}

internal fun List<Assistant>.withLegacyStickerAccess(enabled: Boolean): List<Assistant> =
    if (enabled) ifEmpty { DEFAULT_ASSISTANTS }.map { it.copy(enableStickers = true) } else this

private fun persistSettings(preferences: MutablePreferences, settings: Settings) {
        preferences[SettingsStore.DYNAMIC_COLOR] = settings.dynamicColor
        preferences[SettingsStore.THEME_ID] = settings.themeId
        preferences[SettingsStore.LIQUID_GLASS_ENABLED] = settings.liquidGlassEnabled
        preferences[SettingsStore.LIQUID_GLASS_TEXT_PROTECTION] = settings.liquidGlassTextProtection
        preferences[SettingsStore.LIQUID_GLASS_OPACITY] = settings.liquidGlassOpacity.coerceIn(0, 100)
        preferences[SettingsStore.LIQUID_GLASS_BLUR] = settings.liquidGlassBlur.coerceIn(0, 60)
        preferences[SettingsStore.LIQUID_GLASS_WORKSPACE_OPACITY] = settings.liquidGlassWorkspaceOpacity.coerceIn(0, 100)
        preferences[SettingsStore.LIQUID_GLASS_WORKSPACE_BLUR] = settings.liquidGlassWorkspaceBlur.coerceIn(0, 60)
        preferences[SettingsStore.CUSTOM_THEMES] = JsonInstant.encodeToString(settings.customThemes)
        preferences[SettingsStore.DEVELOPER_MODE] = settings.developerMode
        preferences.writeChatStyleSettings(settings.displaySetting, settings.assistants.withLegacyStickerAccess(settings.stickersEnabled))

        preferences[SettingsStore.ENABLE_WEB_SEARCH] = settings.enableWebSearch
        preferences[SettingsStore.SEND_SESSION_ID_FOR_API_KEY] = settings.sendSessionIdForApiKey
        preferences[SettingsStore.FAVORITE_MODELS] = JsonInstant.encodeToString(settings.favoriteModels)
        preferences[SettingsStore.SELECT_MODEL] = settings.chatModelId.toString()
        preferences[SettingsStore.TITLE_MODEL] = settings.titleModelId.toString()
        preferences[SettingsStore.TRANSLATE_MODEL] = settings.translateModeId.toString()
        preferences[SettingsStore.SUGGESTION_MODEL] = settings.suggestionModelId.toString()
        preferences[SettingsStore.IMAGE_GENERATION_MODEL] = settings.imageGenerationModelId.toString()
        preferences[SettingsStore.IMAGE_REFERENCE_CONFIG] = JsonInstant.encodeToString(settings.imageReferenceConfig)
        preferences[SettingsStore.STICKERS] = JsonInstant.encodeToString(settings.stickers)
        preferences[SettingsStore.STICKER_GROUPS] = JsonInstant.encodeToString(normalizeStickerGroups(settings.stickerGroups))
        preferences.remove(SettingsStore.STICKERS_ENABLED)
        preferences[SettingsStore.IMAGE_GENERATION_OPENAI_CONFIG] =
            JsonInstant.encodeToString(settings.imageGenerationOpenAIConfig)
        preferences[SettingsStore.TITLE_PROMPT] = settings.titlePrompt
        preferences[SettingsStore.TRANSLATION_PROMPT] = settings.translatePrompt
        preferences[SettingsStore.TRANSLATE_THINKING_BUDGET] = settings.translateThinkingBudget
        preferences[SettingsStore.SUGGESTION_PROMPT] = settings.suggestionPrompt
        settings.ocrModelId?.let { preferences[SettingsStore.OCR_MODEL] = it.toString() }
            ?: preferences.remove(SettingsStore.OCR_MODEL)
        preferences[SettingsStore.OCR_PROMPT] = settings.ocrPrompt
        preferences[SettingsStore.OCR_OPENAI_CONFIG] = JsonInstant.encodeToString(settings.ocrOpenAIConfig)
        settings.compressModelId?.let { preferences[SettingsStore.COMPRESS_MODEL] = it.toString() }
            ?: preferences.remove(SettingsStore.COMPRESS_MODEL)
        preferences[SettingsStore.COMPRESS_PROMPT] = settings.compressPrompt
        preferences[SettingsStore.COMPRESS_OPENAI_CONFIG] = JsonInstant.encodeToString(settings.compressOpenAIConfig)
        preferences[SettingsStore.MCP_TOOL_SEMANTIC_CONFIG] =
            JsonInstant.encodeToString(settings.mcpToolSemanticConfig)
        preferences.remove(SettingsStore.VOICE_CALL_AUDIO_TAG_CONFIG)
        preferences.remove(SettingsStore.VOICE_CALL_AUDIO_TAG_MODEL)
        preferences.remove(SettingsStore.ASR_CUSTOM_VOCABULARY)

        preferences[SettingsStore.PROVIDERS] = JsonInstant.encodeToString(settings.providers)
        preferences.writeManualContextWindows(settings)
        preferences[SettingsStore.SELECT_ASSISTANT] = settings.assistantId.toString()
        preferences[SettingsStore.ASSISTANT_TAGS] = JsonInstant.encodeToString(settings.assistantTags)

        preferences[SettingsStore.SEARCH_SERVICES] = JsonInstant.encodeToString(settings.searchServices)
        preferences[SettingsStore.SEARCH_COMMON] = JsonInstant.encodeToString(settings.searchCommonOptions)
        preferences[SettingsStore.SEARCH_SELECTED] = settings.searchServiceSelected.coerceIn(
            0,
            (settings.searchServices.size - 1).coerceAtLeast(0),
        )

        preferences[SettingsStore.MCP_SERVERS] = JsonInstant.encodeToString(settings.mcpServers)
        preferences[SettingsStore.MCP_TOOL_LOADING_POLICY] = settings.mcpToolLoadingPolicy.name
        preferences[SettingsStore.WEBDAV_CONFIG] = JsonInstant.encodeToString(settings.webDavConfig)
        preferences[SettingsStore.S3_CONFIG] = JsonInstant.encodeToString(settings.s3Config)
        preferences[SettingsStore.TTS_PROVIDERS] = JsonInstant.encodeToString(settings.ttsProviders)
        settings.selectedTTSProviderId?.let {
            preferences[SettingsStore.SELECTED_TTS_PROVIDER] = it.toString()
        } ?: preferences.remove(SettingsStore.SELECTED_TTS_PROVIDER)
        preferences[SettingsStore.ASR_PROVIDERS] = JsonInstant.encodeToString(settings.asrProviders)
        settings.selectedASRProviderId?.let {
            preferences[SettingsStore.SELECTED_ASR_PROVIDER] = it.toString()
        } ?: preferences.remove(SettingsStore.SELECTED_ASR_PROVIDER)
        preferences[SettingsStore.MODE_INJECTIONS] = JsonInstant.encodeToString(settings.modeInjections)
        persistModeInjectionFolders(preferences, settings)
        preferences[SettingsStore.LOREBOOKS] = JsonInstant.encodeToString(settings.lorebooks)
        preferences[SettingsStore.LOREBOOK_FOLDERS] = JsonInstant.encodeToString(settings.lorebookFolders)
        preferences[SettingsStore.QUICK_MESSAGES] = JsonInstant.encodeToString(settings.quickMessages)
        preferences[SettingsStore.BACKUP_REMINDER_CONFIG] = JsonInstant.encodeToString(settings.backupReminderConfig)
        preferences[SettingsStore.LAUNCH_COUNT] = settings.launchCount
        preferences[SettingsStore.USAGE_REMINDER_CONFIG] = JsonInstant.encodeToString(settings.usageReminderConfig)
        preferences[SettingsStore.USAGE_REMINDER_STATE] = JsonInstant.encodeToString(settings.usageReminderState)
        preferences[SettingsStore.SPONSOR_ALERT_DISMISSED_AT] = settings.sponsorAlertDismissedAt
}

@Serializable
enum class McpToolLoadingPolicy {
    AUTO,
    ALWAYS_FULL,
    ALWAYS_ON_DEMAND,
}

@Serializable
data class Settings(
    @Transient
    val init: Boolean = false,
    @kotlinx.serialization.Transient
    internal val updateBaseline: SettingsUpdateBaseline? = null,
    val dynamicColor: Boolean = true,
    val themeId: String = PresetThemes[0].id,
    val liquidGlassEnabled: Boolean = false,
    val liquidGlassTextProtection: Boolean = false,
    val liquidGlassOpacity: Int = 20,
    val liquidGlassBlur: Int = 24,
    val liquidGlassWorkspaceOpacity: Int = liquidGlassOpacity,
    val liquidGlassWorkspaceBlur: Int = liquidGlassBlur,
    val customThemes: List<CustomTheme> = emptyList(),
    val developerMode: Boolean = false,
    val displaySetting: DisplaySetting = DisplaySetting(),
    val enableWebSearch: Boolean = false,
    val favoriteModels: List<Uuid> = emptyList(),
    val chatModelId: Uuid = Uuid.random(),
    val titleModelId: Uuid = Uuid.random(),
    val imageGenerationModelId: Uuid = Uuid.random(),
    val imageReferenceConfig: ImageReferenceConfig = ImageReferenceConfig(),
    val imageGenerationOpenAIConfig: ImageGenerationOpenAIConfig = ImageGenerationOpenAIConfig(),
    val titlePrompt: String = DEFAULT_TITLE_PROMPT,
    val translateModeId: Uuid = Uuid.random(),
    val translatePrompt: String = DEFAULT_TRANSLATION_PROMPT,
    val translateThinkingBudget: Int = 0,
    val suggestionModelId: Uuid = Uuid.random(),
    val suggestionPrompt: String = DEFAULT_SUGGESTION_PROMPT,
    val ocrModelId: Uuid? = null,
    val ocrPrompt: String = DEFAULT_OCR_PROMPT,
    val ocrOpenAIConfig: OcrOpenAIConfig = OcrOpenAIConfig(),
    val compressModelId: Uuid? = null,
    val compressPrompt: String = DEFAULT_COMPRESS_PROMPT,
    val compressOpenAIConfig: CompressOpenAIConfig = CompressOpenAIConfig(),
    val mcpToolSemanticConfig: McpToolSemanticConfig = McpToolSemanticConfig(),
    val assistantId: Uuid = DEFAULT_ASSISTANT_ID,
    val providers: List<ProviderSetting> = DEFAULT_PROVIDERS,
    val assistants: List<Assistant> = DEFAULT_ASSISTANTS,
    val assistantTags: List<Tag> = emptyList(),
    val searchServices: List<SearchServiceOptions> = listOf(SearchServiceOptions.DEFAULT),
    val searchCommonOptions: SearchCommonOptions = SearchCommonOptions(),
    val searchServiceSelected: Int = 0,
    val mcpServers: List<McpServerConfig> = emptyList(),
    val mcpToolLoadingPolicy: McpToolLoadingPolicy = McpToolLoadingPolicy.ALWAYS_FULL,
    val webDavConfig: WebDavConfig = WebDavConfig(),
    val s3Config: S3Config = S3Config(),
    val ttsProviders: List<TTSProviderSetting> = DEFAULT_TTS_PROVIDERS,
    val selectedTTSProviderId: Uuid = DEFAULT_SYSTEM_TTS_ID,
    val asrProviders: List<ASRProviderSetting> = emptyList(),
    val selectedASRProviderId: Uuid? = null,
    val modeInjections: List<PromptInjection.ModeInjection> = DEFAULT_MODE_INJECTIONS,
    val modeInjectionFolders: List<ModeInjectionFolder> = emptyList(),
    @kotlinx.serialization.Transient
    internal val modeInjectionFoldersDecodeFailed: Boolean = false,
    val lorebooks: List<Lorebook> = emptyList(),
    val lorebookFolders: List<LorebookFolder> = emptyList(),
    val quickMessages: List<QuickMessage> = emptyList(),
    val backupReminderConfig: BackupReminderConfig = BackupReminderConfig(),
    val launchCount: Int = 0,
    val usageReminderConfig: UsageReminderConfig = UsageReminderConfig(),
    val usageReminderState: UsageReminderState = UsageReminderState(),
    val sponsorAlertDismissedAt: Int = 0,
    val sendSessionIdForApiKey: Boolean = false,
    val stickers: List<Sticker> = emptyList(),
    val stickerGroups: List<String> = emptyList(),
    // 仅用于读取旧版完整设置备份，运行时开关随助手保存。
    val stickersEnabled: Boolean = false,
) {
    companion object {
        // 构造一个用于初始化的settings, 但它不能用于保存，防止使用初始值存储
        fun dummy() = Settings(init = true)
    }
}

@Serializable
data class OcrOpenAIConfig(
    val enabled: Boolean = false,
    val modelId: String = "",
    val apiKey: String = "",
    val baseUrl: String = "https://api.openai.com/v1",
    val chatCompletionsPath: String = "/chat/completions",
    val useResponseApi: Boolean = false,
)

@Serializable
data class CompressOpenAIConfig(
    val enabled: Boolean = false,
    val modelId: String = "",
    val apiKey: String = "",
    val baseUrl: String = "https://api.openai.com/v1",
    val chatCompletionsPath: String = "/chat/completions",
    val useResponseApi: Boolean = false,
    val contextLength: Int? = null,
    val contextLengthFallbackConfirmed: Boolean = false,
    val contextLengthFromApi: Boolean = false,
)

@Serializable
data class ImageGenerationOpenAIConfig(
    val enabled: Boolean = false,
    val modelId: String = "",
    val apiKey: String = "",
    val baseUrl: String = "https://api.openai.com/v1",
    val size: String = "",
)

@Serializable
data class McpToolSemanticConfig(
    val enabled: Boolean = false,
    val modelUuid: Uuid? = null,
    val useSeparateApi: Boolean = false,
    val apiKey: String = "",
    val baseUrl: String = "https://api.openai.com/v1",
    val embeddingModelId: String? = null,
    // Older saves used these fields for text generation or previous model selections.
    val chatModelId: String = "",
    @SerialName("modelId") val legacyModelId: String = "",
    @SerialName("selectedModelId") val legacySelectedModelId: String = "",
)

@Serializable
enum class ChatFontFamily {
    @SerialName("default")
    DEFAULT,
    @SerialName("serif")
    SERIF,
    @SerialName("monospace")
    MONOSPACE,

    @SerialName("custom")
    CUSTOM,
}

@Serializable
data class DisplaySetting(
    val userAvatar: Avatar = Avatar.Dummy,
    val userNickname: String = "",
    val useAppIconStyleLoadingIndicator: Boolean = true,
    val showUserAvatar: Boolean = true,
    val showAssistantBubble: Boolean = false,
    val imessageChatStyle: Boolean = false,
    val showModelIcon: Boolean = true,
    val showModelName: Boolean = true,
    val showDateBelowName: Boolean = false,
    val showTokenUsage: Boolean = true,
    val showThinkingContent: Boolean = true,
    val autoCloseThinking: Boolean = true,
    val showUpdates: Boolean = true,
    val showMessageJumper: Boolean = true,
    val messageJumperOnLeft: Boolean = false,
    val fontSizeRatio: Float = 1.0f,
    val enableMessageGenerationHapticEffect: Boolean = false,
    val skipCropImage: Boolean = false,
    val enableNotificationOnMessageGeneration: Boolean = false,
    val enableLiveUpdateNotification: Boolean = false,
    val codeBlockAutoWrap: Boolean = false,
    val codeBlockAutoCollapse: Boolean = false,
    val showLineNumbers: Boolean = false,
    val ttsOnlyReadQuoted: Boolean = false,
    val ttsEnglishOnly: Boolean = false,
    val showParagraphTtsButtons: Boolean = false,
    val autoPlayTTSAfterGeneration: Boolean = false,
    val pasteLongTextAsFile: Boolean = false,
    val pasteLongTextThreshold: Int = 1000,
    val sendOnEnter: Boolean = false,
    val enableAutoScroll: Boolean = true,
    val enableLatexRendering: Boolean = true,
    val enableBlurEffect: Boolean = false,
    val chatFontFamily: ChatFontFamily = ChatFontFamily.DEFAULT,
    val chatCustomFontPath: String = "",
    val chatCustomFontName: String = "",
    val enableVolumeKeyScroll: Boolean = false,
    val volumeKeyScrollRatio: Float = 1.0f,
    val dismissImmersiveChatTip: Boolean = false,
)

@Serializable
data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val path: String = "rikkahub_backups",
    val items: List<BackupItem> = listOf(
        BackupItem.DATABASE,
        BackupItem.FILES
    ),
) {
    @Serializable
    enum class BackupItem {
        DATABASE,
        FILES,
    }
}

@Serializable
data class BackupReminderConfig(
    val enabled: Boolean = false,
    val intervalDays: Int = 7,
    val lastBackupTime: Long = 0L,
)

fun Settings.isNotConfigured() = providers.all { it.models.isEmpty() }

fun Settings.findModelById(uuid: Uuid): Model? {
    return this.providers.findModelById(uuid)
}

fun List<ProviderSetting>.findModelById(uuid: Uuid): Model? {
    this.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == uuid) {
                return model
            }
        }
    }
    return null
}

fun Settings.getCurrentChatModel(): Model? {
    return findModelById(this.getCurrentAssistant().chatModelId ?: this.chatModelId)
}

fun Settings.getCurrentAssistant(): Assistant {
    return this.assistants.find { it.id == assistantId } ?: this.assistants.first()
}

fun Settings.getAssistantById(id: Uuid): Assistant? {
    return this.assistants.find { it.id == id }
}

fun Settings.getQuickMessagesOfAssistant(assistant: Assistant) =
    quickMessages.filter { it.id in assistant.quickMessageIds }

fun Settings.getSelectedTTSProvider(): TTSProviderSetting? {
    return ttsProviders.firstOrNull { it.id == selectedTTSProviderId }
        ?: ttsProviders.firstOrNull()
}

fun Settings.getSelectedASRProvider(): ASRProviderSetting? {
    return selectedASRProviderId?.let { id ->
        asrProviders.find { it.id == id }
    } ?: asrProviders.firstOrNull()
}

fun Model.findProvider(providers: List<ProviderSetting>, checkOverwrite: Boolean = true): ProviderSetting? {
    val provider = findModelProviderFromList(providers) ?: return null
    val providerOverwrite = this.providerOverwrite
    if (checkOverwrite && providerOverwrite != null) {
        return providerOverwrite.copyProvider(models = emptyList())
    }
    return provider
}

private fun Model.findModelProviderFromList(providers: List<ProviderSetting>): ProviderSetting? {
    providers.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == this.id) {
                return setting
            }
        }
    }
    return null
}

internal val DEFAULT_ASSISTANT_ID = Uuid.parse("0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
internal val DEFAULT_ASSISTANTS = listOf(
    Assistant(
        id = DEFAULT_ASSISTANT_ID,
        name = "",
        systemPrompt = ""
    ),
    Assistant(
        id = Uuid.parse("3d47790c-c415-4b90-9388-751128adb0a0"),
        name = "",
        systemPrompt = """
            You are a helpful assistant, called {{char}}, based on model {{model_name}}.

            ## Info
            - Time: {{cur_datetime}}
            - Locale: {{locale}}
            - Timezone: {{timezone}}
            - Device Info: {{device_info}}
            - System Version: {{system_version}}
            - User Nickname: {{user}}

            ## Hint
            - If the user does not specify a language, reply in the user's primary language.
            - Remember to use Markdown syntax for formatting, and use latex for mathematical expressions.
        """.trimIndent()
    ),
)

val DEFAULT_SYSTEM_TTS_ID = Uuid.parse("026a01a2-c3a0-4fd5-8075-80e03bdef200")
private val DEFAULT_TTS_PROVIDERS = listOf(
    TTSProviderSetting.SystemTTS(
        id = DEFAULT_SYSTEM_TTS_ID,
        name = "",
    ),
    TTSProviderSetting.OpenAI(
        id = Uuid.parse("e36b22ef-ca82-40ab-9e70-60cad861911c"),
        name = "AiHubMix",
        baseUrl = "https://aihubmix.com/v1",
        model = "gpt-4o-mini-tts",
        voice = "alloy",
    )
)


val DEFAULT_MODE_INJECTIONS = listOf(
    PromptInjection.ModeInjection(
        id = Uuid.parse("b87eaf16-f5cd-4ac1-9e4f-b11ae3a61d74"),
        content = LEARNING_MODE_PROMPT,
        position = InjectionPosition.AFTER_SYSTEM_PROMPT,
        name = "Learning Mode"
    )
)
