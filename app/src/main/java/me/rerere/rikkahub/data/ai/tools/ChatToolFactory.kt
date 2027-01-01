package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.ai.mcp.availableMcpTools
import me.rerere.rikkahub.data.ai.tools.runtime.*
import android.graphics.BitmapFactory
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ImageGenerationService
import me.rerere.rikkahub.data.ai.ImageReferenceSubject
import me.rerere.rikkahub.data.ai.resolveImageGenerationTarget
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.buildMcpTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.images.ChatPhotoAspectRatioCache
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.model.momentScopeId
import me.rerere.rikkahub.data.model.momentPersonaName
import me.rerere.rikkahub.data.model.personaScopeId
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.data.voice.effectiveVoiceWorldbook
import me.rerere.rikkahub.service.MomentsPostTarget
import java.util.Base64
import kotlin.uuid.Uuid

internal fun chatImageUrlsNewestFirst(messages: List<UIMessage>): List<String> = buildList {
    messages.asReversed().forEach { message ->
        message.parts.asReversed().forEach { part ->
            when (part) {
                is UIMessagePart.Image -> add(part.url)
                is UIMessagePart.Tool -> part.output.asReversed().forEach { output ->
                    if (output is UIMessagePart.Image) add(output.url)
                }
                else -> Unit
            }
        }
    }
}

internal fun chatImageReferenceMessages(
    live: Conversation,
    request: List<UIMessage>,
    toolStepMessages: List<UIMessage>,
): List<UIMessage> {
    // Regeneration may start in the middle of a chat. An image must be in both
    // the original request and the still-visible history, or new in this very step.
    val requestIds = request.mapTo(hashSetOf()) { it.id }
    val visible = live.messagesForGeneration()
    val hiddenIds = live.messageNodes.asSequence()
        .filter { it.id in live.compressedMessageNodeIds }
        .flatMap { it.messages.asSequence() }.map { it.id }.toHashSet()
    val stepById = toolStepMessages.associateBy { it.id }
    val history = visible.filter { it.id in requestIds }.map { stepById[it.id] ?: it }
    return history + toolStepMessages.filter {
        it.id !in requestIds && it.id !in hiddenIds && it.role == me.rerere.ai.core.MessageRole.ASSISTANT
    }
}

class ChatToolFactory(
    private val localTools: LocalTools,
    private val mcpManager: McpManager,
    private val skillManager: SkillManager,
    private val imageGenerationService: ImageGenerationService,
    private val settingsStore: SettingsStore,
    private val filesManager: FilesManager,
) {
    fun createConversationTools(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        conversation: Conversation,
        voiceCallActive: Boolean = false,
        legacyToolNames: Set<String> = emptySet(),
        backgroundMcp: Boolean = false,
        imageRecall: ChatImageRecall? = null,
        readChatMessages: () -> List<UIMessage> = { conversation.messagesForGeneration() },
    ): List<Tool> {
        val tts = settings.getSelectedTTSProvider()
        val options = assistant.localTools.filterNot { it == LocalToolOption.Tts && tts == null }
        val tools = createTools(
            settings, assistant, model, options, settings.usageReminderConfig.lockEnabled, tts != null,
            momentsPostTarget = if (assistant.momentsEnabled) MomentsPostTarget(
                conversation.momentScopeId(assistant), conversation.id, conversation.momentPersonaName(assistant),
            ) else null,
            anonymousQuestionScopeId = conversation.personaScopeId(assistant).takeIf { assistant.anonymousQuestionBoxEnabled },
            includeBuildTools = true, buildToolAssistantId = assistant.id, buildToolConversationId = conversation.id,
            enabledSkills = assistant.enabledSkills,
            ttsVoiceDirectorGuidance = tts.effectiveVoiceWorldbook(), voiceCallActive = voiceCallActive, legacyToolNames = legacyToolNames,
            backgroundMcp = backgroundMcp,
            activationConversationId = conversation.id,
            readChatImageUrls = { chatImageUrlsNewestFirst(readChatMessages()) },
        )
        return if (imageRecall == null || voiceCallActive || backgroundMcp) tools else tools + imageRecall.tools()
    }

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
        buildToolConversationId: Uuid? = null,
        ttsVoiceDirectorGuidance: String? = null,
        voiceCallActive: Boolean = false,
        legacyToolNames: Set<String> = emptySet(),
        backgroundMcp: Boolean = false,
        activationConversationId: Uuid? = null,
        readChatImageUrls: () -> List<String> = { emptyList() },
    ): List<Tool> {
        val imageGenerationTool = createImageGenerationTool(
            readSettings = { settingsStore.settingsFlowRaw.first() },
            assistant = assistant,
            imageGenerationService = imageGenerationService,
            filesManager = filesManager,
            readChatImageUrls = readChatImageUrls,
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
            buildToolConversationId = buildToolConversationId,
            ttsVoiceDirectorGuidance = ttsVoiceDirectorGuidance,
            allowMomentImageGeneration = momentsPostTarget != null,
            generateMomentImage = if (momentsPostTarget != null) {
                createMomentImageGenerator(assistant)
            } else {
                null
            },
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
            )
        } else {
            emptyList()
        }
        val mcpTools = buildMcpTools(mcpManager.getAllAvailableTools(settings, assistant), legacyToolNames) { serverId, name, args ->
            if (backgroundMcp) {
                // Recheck current authorization inside the connection lock, including after reconnect.
                mcpManager.callToolWithMeta(
                    serverId, name, args, suppressContentLogs = true, backgroundAssistantId = assistant.id,
                ).parts
            } else {
                mcpManager.callTool(serverId, name, args, activationConversationId = activationConversationId)
            }
        }
        val assembled = ToolCatalog.assembleChatTools(
            imageGenerationTool = imageGenerationTool,
            searchTools = searchTools,
            configuredLocalTools = configuredLocalTools,
            allowedLocalNames = allowedLocalNames,
            skillTools = skillTools,
            mcpTools = mcpTools,
            voiceCallActive = false,
        )
        return if (voiceCallActive) VoiceDefinitions(assembled,
            configuredLocalTools.map { it.name }.toSet() - allowedLocalNames + imageGenerationTool.name)
        else assembled
    }

    internal fun createPollingTools(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        conversation: Conversation,
        options: ToolRuntimeOptions,
        call: suspend (Uuid, String, JsonObject) -> List<UIMessagePart>,
    ): List<Tool> {
        val definitions = createConversationTools(
            settings, assistant,
            model,
            conversation, backgroundMcp = true,
        )
        return pollingDefinitions(definitions, pollingTools(settings, assistant, options, call))
    }

    private class VoiceDefinitions(
        val definitions: List<Tool>,
        val unavailable: Set<String>,
    ) : List<Tool> by definitions

    internal companion object {
        // Keep normal schemas and prompts, but never retain foreground execution closures.
        fun pollingDefinitions(definitions: List<Tool>, permitted: List<Tool>): List<Tool> {
            val delegates = permitted.associateBy { it.name }
            return definitions.map { definition ->
                definition.copy(execute = delegates[definition.name]?.execute
                    ?: { error("Tool unavailable during polling") })
            }
        }

        fun pollingTools(
            settings: Settings,
            assistant: Assistant,
            options: ToolRuntimeOptions,
            call: suspend (Uuid, String, JsonObject) -> List<UIMessagePart>,
        ): List<Tool> {
            require(options.scope == ExecutionScope.MCP_POLLING && options.pollTarget != null)
            return buildMcpTools(availableMcpTools(settings, assistant).filterNot { (server, tool) ->
                tool.needsApproval || options.pollTarget == (server.toString() to tool.name)
            }, execute = call)
        }

        fun runtime(
            settings: Settings, assistant: Assistant, tools: List<Tool>, options: ToolRuntimeOptions,
            catalog: ToolCatalog, builtInCount: Int,
        ): ToolRuntimeSession {
            val effective = if (tools is VoiceDefinitions) options.copy(
                scope = ExecutionScope.VOICE_CALL, unavailableInVoice = tools.unavailable,
            ) else options
            val available = tools.filterNot { it.name == "memory_tool" || it.name == EMERGENT_MEMORY_TOOL_NAME }
                .filter { effective.scope == ExecutionScope.VOICE_CALL || effective.scope == ExecutionScope.MCP_POLLING ||
                    effective.scope == ExecutionScope.NORMAL || ToolPolicy.allowed(it, effective) }
            val plan = catalog.createPlan(settings, assistant, available, available.size + builtInCount)
            return ToolRuntimeSession(plan, effective)
        }
    }

    private fun createMomentImageGenerator(
        assistant: Assistant,
    ): suspend (String, Set<ImageReferenceSubject>) -> MomentImageArtifact = { prompt, referenceSubjects ->
        val currentSettings = settingsStore.settingsFlowRaw.first()
        val target = resolveImageGenerationTarget(currentSettings)
        val execution = imageGenerationService.generate(
            target = target,
            params = ImageGenerationParams(
                model = target.model,
                prompt = prompt,
                numOfImages = 1,
                aspectRatio = ImageAspectRatio.SQUARE,
                customHeaders = target.model.customHeaders,
                customBody = target.model.customBodies + target.customBody,
            ),
            settings = currentSettings,
            assistant = assistant,
            referenceSubjects = referenceSubjects,
        )
        val item = execution.result.items.firstOrNull() ?: error("Image generation returned no image.")
        val rawBase64 = item.data.substringAfter("base64,", item.data)
        val bytes = runCatching { Base64.getDecoder().decode(rawBase64) }.getOrNull()
            ?: error("Image generation returned invalid image data.")
        val mimeType = item.mimeType.takeIf(String::isNotBlank) ?: "image/png"
        val extension = mimeType.substringAfter('/', "png")
            .replace("jpeg", "jpg", ignoreCase = true)
            .filter(Char::isLetterOrDigit)
            .ifBlank { "png" }
        val uri = filesManager.createGeneratedImageFilesByByteArrays(
            byteArrays = listOf(bytes),
            displayName = "generated_moment.$extension",
            mimeType = mimeType,
        ).singleOrNull() ?: error("Unable to save generated image.")
        readImageDimensions(bytes)?.let { (width, height) ->
            ChatPhotoAspectRatioCache.record(uri.toString(), width, height)
        }
        MomentImageArtifact(
            uri = uri.toString(),
            referenceSubjectsUsed = execution.referenceSubjectsUsed,
            endpoint = execution.endpoint,
            warning = execution.warning,
        )
    }

    private fun readImageDimensions(bytes: ByteArray): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        return options.outWidth.takeIf { it > 0 }?.let { width ->
            options.outHeight.takeIf { it > 0 }?.let { height -> width to height }
        }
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
