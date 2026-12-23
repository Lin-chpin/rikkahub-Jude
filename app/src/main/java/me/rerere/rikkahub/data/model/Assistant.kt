package me.rerere.rikkahub.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import kotlin.uuid.Uuid

@Serializable
data class Assistant(
    val id: Uuid = Uuid.random(),
    val chatModelId: Uuid? = null, // 如果为null, 使用全局默认模型
    val name: String = "",
    val avatar: Avatar = Avatar.Dummy,
    val useAssistantAvatar: Boolean = false, // 使用助手头像替代模型头像
    val momentsChatStyle: Boolean = false,
    val imessageChatStyle: Boolean = false,
    val momentsEnabled: Boolean = true,
    val anonymousQuestionBoxEnabled: Boolean = true,
    val tags: List<Uuid> = emptyList(),
    val systemPrompt: String = "",
    val temperature: Float? = null,
    val topP: Float? = null,
    // Retained for older serialized assistants; runtime no longer truncates history by message count.
    val contextMessageSize: Int = 0,
    val contextMessageLimitEnabled: Boolean = false,
    val streamOutput: Boolean = true,
    val enableMemory: Boolean = false,
    val enableEmergentMemory: Boolean = false,
    // Retained for older serialized assistants; request paths no longer use these legacy switches.
    val useGlobalMemory: Boolean = false,
    val useConversationMemory: Boolean = false,
    val enableRecentChatsReference: Boolean = false,
    val messageTemplate: String = "{{ message }}",
    val presetMessages: List<UIMessage> = emptyList(),
    val alternateGreetings: List<String> = emptyList(),
    val quickMessageIds: Set<Uuid> = emptySet(),
    val regexes: List<AssistantRegex> = emptyList(),
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val maxTokens: Int? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val mcpServers: Set<Uuid> = emptySet(),
    val localTools: List<LocalToolOption> = listOf(LocalToolOption.TimeInfo),
    val webSearchEnabled: Boolean = true,
    val voiceCallVisualEnabled: Boolean = false,
    val enableAiMessageQuote: Boolean = false,
    val background: String? = null,
    val backgroundOpacity: Float = 1.0f,
    val backgroundCrop: BackgroundCropTransform = BackgroundCropTransform(),
    val voiceCallBackground: String? = null,
    val voiceCallBackgroundOpacity: Float = 1.0f,
    val voiceCallBackgroundCrop: BackgroundCropTransform = BackgroundCropTransform(),
    val modeInjectionIds: Set<Uuid> = emptySet(),      // 关联的模式注入 ID
    val lorebookIds: Set<Uuid> = emptySet(),            // 关联的 Lorebook ID
    val enabledSkills: Set<String> = emptySet(),        // 启用的 skill 名称列表
    val enableTimeReminder: Boolean = false,            // 时间间隔提醒注入
    val allowConversationSystemPrompt: Boolean = false, // 允许对话单独重写 system prompt
    val allowConversationPromptInjection: Boolean = false, // 允许对话单独绑定提示词注入
    val autoCompressConfig: AutoCompressConfig? = null,
    val defaultCompressionTimeMode: CompressionTimeMode? = null,
    // This preference filters only the chat rendering; stored message parts remain intact.
    val hideChatThinkingAndToolCards: Boolean = false,
    val enableStickers: Boolean = false,
)

/** Normalized pan keeps the same crop choice usable across different background viewport sizes. */
@Serializable
data class BackgroundCropTransform(
    val zoom: Float = 1f,
    val horizontalOffset: Float = 0f,
    val verticalOffset: Float = 0f,
) {
    fun normalized(): BackgroundCropTransform = copy(
        zoom = zoom.takeIf(Float::isFinite)?.coerceIn(MIN_ZOOM, MAX_ZOOM) ?: 1f,
        horizontalOffset = horizontalOffset.takeIf(Float::isFinite)?.coerceIn(-1f, 1f) ?: 0f,
        verticalOffset = verticalOffset.takeIf(Float::isFinite)?.coerceIn(-1f, 1f) ?: 0f,
    )

    private companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 4f
    }
}

@Serializable
data class QuickMessage(
    val id: Uuid = Uuid.random(),
    val title: String = "",
    val content: String = "",
)

@Serializable
data class AssistantMemory(
    val id: Int,
    val content: String = "",
)

@Serializable
enum class AssistantAffectScope {
    USER,
    ASSISTANT,
}

@Serializable
data class AssistantRegex(
    val id: Uuid,
    val name: String = "",
    val enabled: Boolean = true,
    val findRegex: String = "", // 正则表达式
    val replaceString: String = "", // 替换字符串
    val affectingScope: Set<AssistantAffectScope> = setOf(),
    val visualOnly: Boolean = false, // 是否仅在视觉上影响
    val replaceFirstOnly: Boolean = false,
)

fun String.replaceRegexes(
    assistant: Assistant?,
    scope: AssistantAffectScope,
    visual: Boolean = false,
    lorebooks: List<Lorebook> = emptyList(),
): String {
    if (assistant == null) return this
    val presetRegexes = lorebooks
        .filter { it.enabled && it.id in assistant.lorebookIds }
        .flatMap { it.responseRegexes }
    val regexes = assistant.regexes + presetRegexes
    if (regexes.isEmpty()) return this
    return regexes.fold(this) { acc, regex ->
        if (regex.enabled && regex.visualOnly == visual && regex.affectingScope.contains(scope)) {
            try {
                val pattern = Regex(regex.findRegex)
                val result = if (regex.replaceFirstOnly) {
                    pattern.replaceFirst(acc, regex.replaceString)
                } else {
                    pattern.replace(acc, regex.replaceString)
                }
                // println("Regex: ${regex.findRegex} -> ${result}")
                result
            } catch (e: Exception) {
                e.printStackTrace()
                // 如果正则表达式格式错误，返回原字符串
                acc
            }
        } else {
            acc
        }
    }
}

fun Assistant.hasScriptedLorebookHtml(lorebooks: List<Lorebook>): Boolean = lorebooks
    .asSequence()
    .filter { it.enabled && it.id in lorebookIds }
    .flatMap { it.responseRegexes.asSequence() }
    .any { it.enabled && it.replaceString.contains("<!DOCTYPE html", ignoreCase = true) && it.replaceString.contains("<script", ignoreCase = true) }

/**
 * 注入位置
 */
@Serializable
enum class InjectionPosition {
    @SerialName("before_system_prompt")
    BEFORE_SYSTEM_PROMPT,   // 系统提示词之前

    @SerialName("after_system_prompt")
    AFTER_SYSTEM_PROMPT,    // 系统提示词之后（最常用）

    @SerialName("top_of_chat")
    TOP_OF_CHAT,            // 对话最开头（第一条用户消息之前）

    @SerialName("bottom_of_chat")
    BOTTOM_OF_CHAT,         // 最新消息之前（当前用户输入之前）

    @SerialName("at_depth")
    AT_DEPTH,               // 在指定深度位置插入（从最新消息往前数）
}

/**
 * 提示词注入
 *
 * - ModeInjection: 基于模式开关的注入（如学习模式）
 * - RegexInjection: 基于正则匹配的注入（Lorebook）
 */
@Serializable
sealed class PromptInjection {
    abstract val id: Uuid
    abstract val name: String
    abstract val enabled: Boolean
    abstract val priority: Int
    abstract val position: InjectionPosition
    abstract val content: String
    abstract val injectDepth: Int  // AT_DEPTH：本项目按 1 开始；导入的酒馆条目支持 depth 0
    abstract val role: MessageRole  // 注入角色：USER 或 ASSISTANT

    /**
     * 模式注入 - 基于开关状态触发
     */
    @Serializable
    @SerialName("mode")
    data class ModeInjection(
        override val id: Uuid = Uuid.random(),
        override val name: String = "",
        override val enabled: Boolean = true,
        override val priority: Int = 0,
        override val position: InjectionPosition = InjectionPosition.AFTER_SYSTEM_PROMPT,
        override val content: String = "",
        override val injectDepth: Int = 4,
        override val role: MessageRole = MessageRole.USER,
        val folderId: Uuid? = null,
    ) : PromptInjection()

    /**
     * 正则注入 - 基于内容匹配触发（世界书）
     */
    @Serializable
    @SerialName("regex")
    data class RegexInjection(
        override val id: Uuid = Uuid.random(),
        override val name: String = "",
        override val enabled: Boolean = true,
        override val priority: Int = 0,
        override val position: InjectionPosition = InjectionPosition.AFTER_SYSTEM_PROMPT,
        override val content: String = "",
        override val injectDepth: Int = 4,
        override val role: MessageRole = MessageRole.USER,
        val keywords: List<String> = emptyList(),  // 触发关键词
        val useRegex: Boolean = false,             // 是否使用正则匹配
        val caseSensitive: Boolean = false,        // 大小写敏感
        val scanDepth: Int = 4,                    // 扫描最近N条消息
        val constantActive: Boolean = false,       // 常驻激活（无需匹配）
        val modelConditionRegex: String? = null,
        val modelConditionIgnoreCase: Boolean = false,
        val preserveRole: Boolean = false,
        val tavernPresetSlot: String? = null,
    ) : PromptInjection()
}

/**
 * Lorebook - 组织管理多个 RegexInjection
 */
@Serializable
data class Lorebook(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val description: String = "",
    val enabled: Boolean = true,
    val entries: List<PromptInjection.RegexInjection> = emptyList(),
    val responseRegexes: List<AssistantRegex> = emptyList(),
    val folderId: Uuid? = null,
    val emergentMemoryOwnerKey: String? = null,
)

@Serializable
data class LorebookFolder(
    val id: Uuid = Uuid.random(),
    val name: String = "",
)

@Serializable
data class ModeInjectionFolder(
    val id: Uuid = Uuid.random(),
    val name: String = "",
)

/**
 * 检查 RegexInjection 是否被触发
 *
 * @param context 要扫描的上下文文本
 * @return 是否触发
 */
fun PromptInjection.RegexInjection.isTriggered(context: String, modelId: String? = null): Boolean {
    if (!enabled) return false
    modelConditionRegex?.let { condition ->
        val matchesModel = runCatching {
            Regex(
                condition,
                if (modelConditionIgnoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet(),
            ).containsMatchIn(modelId.orEmpty())
        }.getOrDefault(false)
        if (!matchesModel) return false
    }
    if (constantActive) return true
    if (keywords.isEmpty()) return false

    return keywords.any { keyword ->
        if (useRegex) {
            try {
                val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
                Regex(keyword, options).containsMatchIn(context)
            } catch (e: Exception) {
                false
            }
        } else {
            if (caseSensitive) {
                context.contains(keyword)
            } else {
                context.contains(keyword, ignoreCase = true)
            }
        }
    }
}

/**
 * 从消息列表中提取用于匹配的上下文文本
 *
 * @param messages 消息列表
 * @param scanDepth 扫描深度（最近N条消息）
 * @return 拼接的文本内容
 */
fun extractContextForMatching(
    messages: List<UIMessage>,
    scanDepth: Int
): String {
    return messages
        .takeLast(scanDepth)
        .joinToString("\n") { it.toText() }
}

/**
 * 获取所有被触发的注入，按优先级排序
 *
 * @param injections 所有注入规则
 * @param context 上下文文本
 * @return 被触发的注入列表，按优先级降序排列
 */
fun getTriggeredInjections(
    injections: List<PromptInjection.RegexInjection>,
    context: String,
    modelId: String? = null,
): List<PromptInjection.RegexInjection> {
    return injections
        .filter { it.isTriggered(context, modelId) }
        .sortedByDescending { it.priority }
}
