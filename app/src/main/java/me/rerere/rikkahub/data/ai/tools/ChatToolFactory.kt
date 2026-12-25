package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.flow.first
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
    conversationMessages: List<UIMessage>,
    toolStepMessages: List<UIMessage>,
): List<UIMessage> {
    val originalIds = conversationMessages.mapTo(hashSetOf()) { it.id }
    val stepById = toolStepMessages.associateBy { it.id }
    // The tool step owns fresh output, while the full conversation supplies compressed history.
    return conversationMessages.map { stepById[it.id] ?: it } +
        toolStepMessages.filterNot { it.id in originalIds }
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
        readChatMessages: () -> List<UIMessage> = { conversation.currentMessages },
    ): List<Tool> {
        val tts = settings.getSelectedTTSProvider()
        val options = assistant.localTools.filterNot { it == LocalToolOption.Tts && tts == null }
        return createTools(
            settings, assistant, model, options, settings.usageReminderConfig.lockEnabled, tts != null,
            momentsPostTarget = if (assistant.momentsEnabled) MomentsPostTarget(
                conversation.momentScopeId(assistant), conversation.id, conversation.momentPersonaName(assistant),
            ) else null,
            anonymousQuestionScopeId = conversation.personaScopeId(assistant).takeIf { assistant.anonymousQuestionBoxEnabled },
            includeBuildTools = true, buildToolAssistantId = assistant.id, enabledSkills = assistant.enabledSkills,
            ttsVoiceDirectorGuidance = tts.effectiveVoiceWorldbook(), voiceCallActive = voiceCallActive, legacyToolNames = legacyToolNames,
            readChatImageUrls = { chatImageUrlsNewestFirst(readChatMessages()) },
        )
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
        ttsVoiceDirectorGuidance: String? = null,
        voiceCallActive: Boolean = false,
        legacyToolNames: Set<String> = emptySet(),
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
