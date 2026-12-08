package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.flow.first
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.ImageGenerationService
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.buildMcpTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.service.MomentsPostTarget
import kotlin.uuid.Uuid

class ChatToolFactory(
    private val localTools: LocalTools,
    private val mcpManager: McpManager,
    private val skillManager: SkillManager,
    private val imageGenerationService: ImageGenerationService,
    private val settingsStore: SettingsStore,
    private val filesManager: FilesManager,
) {
    fun createTools(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        localToolOptions: List<LocalToolOption>,
        usageLockEnabled: Boolean,
        voiceCallConfigured: Boolean,
        momentsPostTarget: MomentsPostTarget?,
        anonymousQuestionScopeId: Uuid?,
        includeBuildTools: Boolean,
        buildToolAssistantId: Uuid?,
        enabledSkills: Set<String>,
        ttsVoiceDirectorGuidance: String? = null,
        voiceCallActive: Boolean = false,
        legacyToolNames: Set<String> = emptySet(),
    ): List<Tool> {
        val imageGenerationTool = createImageGenerationTool(
            readSettings = { settingsStore.settingsFlowRaw.first() },
            assistant = assistant,
            imageGenerationService = imageGenerationService,
            filesManager = filesManager,
        )
        val searchTools = if (
            shouldCreateSearchTools(
                globalEnabled = settings.enableWebSearch,
                assistantEnabled = assistant.webSearchEnabled,
                modelHasBuiltInSearch = BuiltInTools.Search in model.tools,
            )
        ) {
            createSearchTools(settings)
        } else {
            emptyList()
        }
        val configuredLocalTools = localTools.getTools(
            options = localToolOptions,
            usageLockEnabled = usageLockEnabled,
            voiceCallConfigured = voiceCallConfigured,
            momentsPostTarget = momentsPostTarget,
            anonymousQuestionScopeId = anonymousQuestionScopeId,
            includeBuildTools = includeBuildTools,
            buildToolAssistantId = buildToolAssistantId,
            ttsVoiceDirectorGuidance = ttsVoiceDirectorGuidance,
        )
        val allowedLocalNames = if (voiceCallActive) {
            localTools.getTools(
                options = localToolOptions.filterNot { it == LocalToolOption.Tts || it == LocalToolOption.VoiceCall },
                usageLockEnabled = usageLockEnabled,
            ).mapTo(mutableSetOf()) { it.name }
        } else {
            configuredLocalTools.mapTo(mutableSetOf()) { it.name }
        }
        val skillTools = if (enabledSkills.isNotEmpty()) {
            createSkillTools(
                enabledSkills = enabledSkills,
                allSkills = skillManager.listSkills(),
                skillManager = skillManager,
            )
        } else {
            emptyList()
        }
        val mcpTools = buildMcpTools(mcpManager.getAllAvailableTools(settings, assistant), legacyToolNames) { serverId, name, args ->
            mcpManager.callTool(serverId, name, args)
        }
        return ToolCatalog.assembleChatTools(
            imageGenerationTool = imageGenerationTool,
            searchTools = searchTools,
            configuredLocalTools = configuredLocalTools,
            allowedLocalNames = allowedLocalNames,
            skillTools = skillTools,
            mcpTools = mcpTools,
            voiceCallActive = voiceCallActive,
        )
    }
}

internal fun shouldCreateSearchTools(
    globalEnabled: Boolean,
    assistantEnabled: Boolean,
    modelHasBuiltInSearch: Boolean,
): Boolean = globalEnabled && assistantEnabled && !modelHasBuiltInSearch

internal fun Model.withSearchToolsEnabled(enabled: Boolean): Model =
    if (enabled) this else copy(tools = tools - BuiltInTools.Search)

// Keep tool definitions and ordering identical across normal chat and active voice calls for prompt caching;
// disallowed tools remain declared with approval disabled and an execution guard.
internal fun assembleChatTools(
    imageGenerationTool: Tool,
    searchTools: Collection<Tool>,
    configuredLocalTools: List<Tool>,
    allowedLocalNames: Set<String>,
    skillTools: List<Tool>,
    mcpTools: List<Tool>,
    voiceCallActive: Boolean,
): List<Tool> = ToolCatalog.assembleChatTools(
    imageGenerationTool = imageGenerationTool,
    searchTools = searchTools,
    configuredLocalTools = configuredLocalTools,
    allowedLocalNames = allowedLocalNames,
    skillTools = skillTools,
    mcpTools = mcpTools,
    voiceCallActive = voiceCallActive,
)
