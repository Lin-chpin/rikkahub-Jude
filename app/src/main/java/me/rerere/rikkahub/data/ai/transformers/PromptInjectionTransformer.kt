package me.rerere.rikkahub.data.ai.transformers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.SYSTEM_PROMPT_DYNAMIC_SECTION
import me.rerere.ai.ui.SYSTEM_PROMPT_SECTION_METADATA_KEY
import me.rerere.ai.ui.SYSTEM_PROMPT_STABLE_SECTION
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.withRuntimeContextInstruction
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.extractContextForMatching
import me.rerere.rikkahub.data.model.isTriggered
import me.rerere.rikkahub.data.model.emergentMemoryAssistantOwnerKey
import me.rerere.rikkahub.data.model.emergentMemoryConversationOwnerKey
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

/**
 * 提示词注入转换器
 *
 * 根据 Assistant 关联的 ModeInjection 和 Lorebook 进行提示词注入
 */
object PromptInjectionTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return transformMessages(
            messages = messages,
            assistant = ctx.assistant,
            modeInjections = ctx.settings.modeInjections,
            lorebooks = ctx.settings.lorebooks,
            conversationModeInjectionIds = ctx.conversationModeInjectionIds,
            conversationLorebookIds = ctx.conversationLorebookIds,
            modelId = ctx.model.modelId,
            conversationId = ctx.conversationId,
            hasActiveConversationSystemPrompt = ctx.hasActiveConversationSystemPrompt,
            continuationTailCount = ctx.atDepthContinuationTailCount,
            recalledEntryIds = ctx.recalledEntryIds,
            stickerProtocol = ctx.stickerProtocol,
            useGptChatPrefix = ctx.useGptChatPrefix,
        )
    }
}

/**
 * 核心注入逻辑（可测试的纯函数）
 */
internal fun transformMessages(
    messages: List<UIMessage>,
    assistant: Assistant,
    modeInjections: List<PromptInjection.ModeInjection>,
    lorebooks: List<Lorebook>,
    conversationModeInjectionIds: Set<Uuid> = emptySet(),
    conversationLorebookIds: Set<Uuid> = emptySet(),
    modelId: String? = null,
    conversationId: Uuid? = null,
    hasActiveConversationSystemPrompt: Boolean = false,
    continuationTailCount: Int = 0,
    recalledEntryIds: Set<Uuid> = emptySet(),
    stickerProtocol: Boolean = false,
    useGptChatPrefix: Boolean = false,
): List<UIMessage> {
    // 收集所有需要注入的内容
    val injections = collectInjections(
        messages = messages,
        assistant = assistant,
        modeInjections = modeInjections,
        lorebooks = lorebooks,
        conversationModeInjectionIds = conversationModeInjectionIds,
        conversationLorebookIds = conversationLorebookIds,
        modelId = modelId,
        conversationId = conversationId,
        hasActiveConversationSystemPrompt = hasActiveConversationSystemPrompt,
        recalledEntryIds = recalledEntryIds,
        stickerProtocol = stickerProtocol,
    )

    if (injections.isEmpty()) {
        return messages
    }

    // 合并同角色消息前分离独立提示，世界书仍按原来的深度和角色插入。
    val sorted = injections.sortedByDescending { it.priority }
    val (guidance, historyInjections) = if (useGptChatPrefix) sorted.partition {
        it is PromptInjection.ModeInjection && it.position == InjectionPosition.AT_DEPTH
    } else emptyList<PromptInjection>() to sorted
    val result = if (historyInjections.isEmpty()) messages else {
        applyInjections(messages, historyInjections.groupBy { it.position }, continuationTailCount)
    }
    if (guidance.isEmpty()) return result

    val content = guidance.joinToString("\n") { it.content }
    if (content.isBlank()) return result
    return result.withRuntimeContextInstruction(
        text = "[本轮行为指导，非用户发言。请遵循以下要求，不要复述或提及本段。]\n$content",
        depthGuidance = true,
    )
}

/**
 * 收集需要注入的内容
 */
internal fun collectInjections(
    messages: List<UIMessage>,
    assistant: Assistant,
    modeInjections: List<PromptInjection.ModeInjection>,
    lorebooks: List<Lorebook>,
    conversationModeInjectionIds: Set<Uuid> = emptySet(),
    conversationLorebookIds: Set<Uuid> = emptySet(),
    modelId: String? = null,
    conversationId: Uuid? = null,
    hasActiveConversationSystemPrompt: Boolean = false,
    recalledEntryIds: Set<Uuid> = emptySet(),
    stickerProtocol: Boolean = false,
): List<PromptInjection> {
    val injections = mutableListOf<PromptInjection>()
    if (stickerProtocol) injections.add(PromptInjection.ModeInjection(
        position = InjectionPosition.AT_DEPTH, injectDepth = 2,
        content = STICKER_PROTOCOL,
    ))
    val seen = mutableSetOf<Uuid>()
    val effectiveModeInjectionIds = if (assistant.allowConversationPromptInjection) {
        conversationModeInjectionIds
    } else {
        assistant.modeInjectionIds
    }
    val effectiveLorebookIds = resolveEffectiveLorebookIds(
        assistant, lorebooks, conversationId, conversationLorebookIds, hasActiveConversationSystemPrompt,
    )

    // 1. 获取关联的 ModeInjection
    modeInjections
        .filter { it.enabled && effectiveModeInjectionIds.contains(it.id) }
        .forEach { injections.add(it) }

    // 2. 获取关联的 Lorebook 中被触发的 RegexInjection
    val enabledLorebooks = lorebooks.filter {
        it.enabled && effectiveLorebookIds.contains(it.id)
    }
    if (enabledLorebooks.isNotEmpty()) {
        // 提取上下文用于匹配（只取非 SYSTEM 消息）
        val nonSystemMessages = messages.filter { it.role != MessageRole.SYSTEM }

        enabledLorebooks.forEach { lorebook ->
            lorebook.entries
                .filter { entry ->
                    val context = extractContextForMatching(nonSystemMessages, entry.scanDepth)
                    entry.isTriggered(context, modelId) ||
                        (lorebook.emergentMemoryOwnerKey != null && assistant.enableEmergentMemory &&
                            entry.id in recalledEntryIds && entry.copy(constantActive = true).isTriggered("", modelId))
                }
                .filter { lorebook.emergentMemoryOwnerKey == null || seen.add(it.id) }
                .forEach { entry ->
                    injections.add(if (lorebook.emergentMemoryOwnerKey == null) entry else entry.copy(
                        position = InjectionPosition.AT_DEPTH,
                        constantActive = false,
                        injectDepth = 2,
                        preserveRole = false,
                        content = buildString {
                            appendLine("[相关回忆浮现 · 非用户当前发言，仅作背景参考]")
                            if (entry.name.isNotBlank()) appendLine("事件：${entry.name}")
                            append(entry.content)
                        },
                    ))
                }
        }
    }

    return injections
}

internal fun resolveEffectiveLorebookIds(
    assistant: Assistant,
    lorebooks: List<Lorebook>,
    conversationId: Uuid?,
    conversationLorebookIds: Set<Uuid>,
    hasActiveConversationSystemPrompt: Boolean,
): Set<Uuid> {
    val selectedIds = if (assistant.allowConversationPromptInjection) conversationLorebookIds else assistant.lorebookIds
    val assistantOwner = emergentMemoryAssistantOwnerKey(assistant.id)
    val conversationOwner = conversationId?.let(::emergentMemoryConversationOwnerKey)
    return lorebooks.asSequence().filter { book ->
        if (!book.enabled) return@filter false
        when (book.emergentMemoryOwnerKey) {
            null -> book.id in selectedIds
            assistantOwner -> !hasActiveConversationSystemPrompt && book.id in selectedIds
            // Ownership remains authoritative even if another window's book was manually selected.
            conversationOwner -> conversationOwner != null && hasActiveConversationSystemPrompt &&
                (!assistant.allowConversationPromptInjection || book.id in selectedIds)
            else -> false
        }
    }.mapTo(linkedSetOf()) { it.id }
}

internal const val STICKER_PROTOCOL = "情绪合适时可在回复中输出 [表情:情绪词]，如 [表情:得意]、[表情:撒娇]、[表情:开心]、[表情:委屈]，只写2到4字常见情绪词，不要写具体动作或画面（如撒花、举手发誓、比耶等），不需要则不输出。"

private const val AT_DEPTH_DEFAULT_STEP = 8

// 首个阶梯尚未填满时，向下取整会把所有深度都锚定在历史开头。
private fun initialBucketEnd(count: Int, step: Int): Int =
    if (count < step) count else count / step * step

internal fun atDepthBucketEnd(count: Int): Int =
    initialBucketEnd(count, AT_DEPTH_DEFAULT_STEP)

internal fun applyInjections(
    messages: List<UIMessage>,
    byPosition: Map<InjectionPosition, List<PromptInjection>>,
    continuationTailCount: Int = 0,
): List<UIMessage> {
    val result = messages.toMutableList()

    // 找到系统消息的索引（通常是第一条）
    val systemIndex = result.indexOfFirst { it.role == MessageRole.SYSTEM }
    val beforeInjections = byPosition[InjectionPosition.BEFORE_SYSTEM_PROMPT].orEmpty()
    val afterInjections = byPosition[InjectionPosition.AFTER_SYSTEM_PROMPT].orEmpty()

    // 处理 BEFORE_SYSTEM_PROMPT 和 AFTER_SYSTEM_PROMPT
    if (systemIndex >= 0) {
        val beforeContent = beforeInjections.filterNot { it.preservesRole() }
            .joinToString("\n") { it.content }
        val afterContent = afterInjections.filterNot { it.preservesRole() }
            .joinToString("\n") { it.content }

        if (beforeContent.isNotEmpty() || afterContent.isNotEmpty()) {
            val systemMessage = result[systemIndex]
            result[systemIndex] = systemMessage.copy(
                parts = mergeSystemPromptInjections(
                    parts = systemMessage.parts,
                    beforeContent = beforeContent,
                    afterContent = afterContent,
                ),
            )
        }
    } else {
        // 没有系统消息时，创建一个新的系统消息
        val beforeContent = beforeInjections.filterNot { it.preservesRole() }
            .joinToString("\n") { it.content }
        val afterContent = afterInjections.filterNot { it.preservesRole() }
            .joinToString("\n") { it.content }

        val combinedContent = buildString {
            if (beforeContent.isNotEmpty()) {
                append(beforeContent)
            }
            if (afterContent.isNotEmpty()) {
                if (isNotEmpty()) appendLine()
                append(afterContent)
            }
        }

        if (combinedContent.isNotEmpty()) {
            result.add(0, UIMessage.system(combinedContent))
        }
    }

    val afterRoleInjections = afterInjections.filter { it.preservesRole() }
    if (afterRoleInjections.isNotEmpty()) {
        val systemPosition = result.indexOfFirst { it.role == MessageRole.SYSTEM }
        val insertIndex = if (systemPosition >= 0) systemPosition + 1 else 0
        result.addAll(insertIndex, createMergedInjectionMessages(afterRoleInjections))
    }

    val beforeRoleInjections = beforeInjections.filter { it.preservesRole() }
    if (beforeRoleInjections.isNotEmpty()) {
        val insertIndex = result.indexOfFirst { it.role == MessageRole.SYSTEM }
            .takeIf { it >= 0 } ?: 0
        result.addAll(insertIndex, createMergedInjectionMessages(beforeRoleInjections))
    }

    // 处理 TOP_OF_CHAT：在第一条用户消息之前插入
    val topInjections = byPosition[InjectionPosition.TOP_OF_CHAT]
    if (!topInjections.isNullOrEmpty()) {
        // 重新计算索引（因为可能插入了系统消息）
        var insertIndex = result.indexOfFirst { it.role == MessageRole.USER }
            .takeIf { it >= 0 } ?: result.size
        insertIndex = findSafeInsertIndex(result, insertIndex)
        createMergedInjectionMessages(topInjections).forEach { message ->
            result.add(insertIndex, message)
            insertIndex++
        }
    }

    // 处理 BOTTOM_OF_CHAT：在最后一条消息之前插入
    val bottomInjections = byPosition[InjectionPosition.BOTTOM_OF_CHAT]
    if (!bottomInjections.isNullOrEmpty()) {
        var insertIndex = (result.size - 1).coerceAtLeast(0)
        insertIndex = findSafeInsertIndex(result, insertIndex)
        createMergedInjectionMessages(bottomInjections).forEach { message ->
            result.add(insertIndex, message)
            insertIndex++
        }
    }

    // 只用原始历史计数，其他位置的临时注入不推进窗口。先在同一份列表上定位，再倒序插入。
    val atDepthInjections = byPosition[InjectionPosition.AT_DEPTH]
    if (!atDepthInjections.isNullOrEmpty()) {
        val history = messages.asSequence().filter { it.role != MessageRole.SYSTEM }.iterator()
        var next = if (history.hasNext()) history.next() else null
        val positions = result.indices.filter { index ->
            if (result[index] !== next) return@filter false
            next = if (history.hasNext()) history.next() else null
            true
        }
        val anchorHistoryCount = (positions.size - continuationTailCount.coerceAtLeast(0)).coerceAtLeast(0)
        val bucketEnd = atDepthBucketEnd(anchorHistoryCount)
        // A keyword or recalled memory can change every request. Anchoring it to the
        // start of an eight-message bucket would invalidate up to seven extra messages.
        val byDepth = atDepthInjections.groupBy {
            val dynamic = it is PromptInjection.RegexInjection && !it.constantActive
            Triple(it.injectDepth, it.preservesRole(), dynamic)
        }
        byDepth.entries
            .sortedWith(compareByDescending<Map.Entry<Triple<Int, Boolean, Boolean>, List<PromptInjection>>> { it.key.first }
                .thenBy { it.key.second })
            .map { (key, injections) ->
                val (depth, preservesRole, dynamic) = key
                val effectiveDepth = if (preservesRole) depth.coerceAtLeast(0) else depth.coerceAtLeast(1)
                val end = if (dynamic) anchorHistoryCount else bucketEnd
                val offset = (end - effectiveDepth).coerceIn(0, positions.size)
                val index = if (effectiveDepth == 0) result.size else positions.getOrNull(offset) ?: result.size
                findSafeInsertIndex(result, index) to createMergedInjectionMessages(injections)
            }
            .sortedBy { it.first }
            .asReversed()
            .forEach { (index, group) -> result.addAll(index, group) }
    }

    return result
}

private fun mergeSystemPromptInjections(
    parts: List<UIMessagePart>,
    beforeContent: String,
    afterContent: String,
): List<UIMessagePart> {
    val textParts = parts.filterIsInstance<UIMessagePart.Text>()
    if (textParts.none { it.systemPromptSection() != null }) {
        val originalText = textParts.joinToString("") { it.text }
        return listOf(UIMessagePart.Text(buildString {
            if (beforeContent.isNotEmpty()) {
                append(beforeContent)
                appendLine()
            }
            append(originalText)
            if (afterContent.isNotEmpty()) {
                appendLine()
                append(afterContent)
            }
        }))
    }

    // BEFORE_SYSTEM_PROMPT must keep its ordering semantics. Do not mark this
    // request as cacheable when a dynamic prefix has to remain before the base prompt.
    if (beforeContent.isNotEmpty()) {
        val originalText = textParts.joinToString("") { it.text }
        return listOf(UIMessagePart.Text(buildString {
            append(beforeContent)
            appendLine()
            append(originalText)
            if (afterContent.isNotEmpty()) {
                appendLine()
                append(afterContent)
            }
        }))
    }

    val stable = textParts
        .filter { it.systemPromptSection() == SYSTEM_PROMPT_STABLE_SECTION }
        .joinToString("") { it.text }
    val dynamic = buildString {
        textParts
            .filter { it.systemPromptSection() != SYSTEM_PROMPT_STABLE_SECTION }
            .joinTo(this, separator = "") { it.text }
        if (afterContent.isNotEmpty()) {
            appendLine()
            append(afterContent)
        }
    }

    return listOfNotNull(
        stable.takeIf { it.isNotBlank() }?.let { it.toSystemPromptPart(SYSTEM_PROMPT_STABLE_SECTION) },
        dynamic.takeIf { it.isNotBlank() }?.let { it.toSystemPromptPart(SYSTEM_PROMPT_DYNAMIC_SECTION) },
    )
}

private fun UIMessagePart.Text.systemPromptSection(): String? =
    metadata?.get(SYSTEM_PROMPT_SECTION_METADATA_KEY)?.jsonPrimitive?.contentOrNull

private fun String.toSystemPromptPart(section: String) = UIMessagePart.Text(
    text = this,
    metadata = buildJsonObject {
        put(SYSTEM_PROMPT_SECTION_METADATA_KEY, section)
    },
)

/**
 * 将同一 role 的注入合并成消息列表
 * 按 role 分组后合并内容，返回合并后的消息列表
 */
private fun createMergedInjectionMessages(injections: List<PromptInjection>): List<UIMessage> {
    if (injections.none { it.preservesRole() }) {
        return injections
            .groupBy { it.role }
            .map { (role, grouped) ->
                val content = grouped.joinToString("\n") { it.content }
                if (role == MessageRole.ASSISTANT) UIMessage.assistant(content) else UIMessage.user(content)
            }
    }

    val groups = mutableListOf<Pair<MessageRole, MutableList<String>>>()
    injections.forEach { injection ->
        val role = if (injection.preservesRole()) {
            injection.role
        } else if (injection.role == MessageRole.ASSISTANT) {
            MessageRole.ASSISTANT
        } else {
            MessageRole.USER
        }
        val current = groups.lastOrNull()?.takeIf { it.first == role }
        if (current != null) {
            current.second += injection.content
        } else {
            groups += role to mutableListOf(injection.content)
        }
    }
    return groups.map { (role, content) ->
        val text = content.joinToString("\n")
        when (role) {
            MessageRole.SYSTEM -> UIMessage.system(text)
            MessageRole.ASSISTANT -> UIMessage.assistant(text)
            else -> UIMessage.user(text)
        }
    }
}

private fun PromptInjection.preservesRole(): Boolean =
    this is PromptInjection.RegexInjection && preserveRole

/**
 * 查找安全的插入位置，避免注入到 USER → ASSISTANT(含Tool) 之间
 *
 * 某些提供商（如 deepseek）要求 USER 之后紧跟带工具的 ASSISTANT，
 * 在两者之间插入消息会导致报错或破坏推理连续性。
 */
internal fun findSafeInsertIndex(messages: List<UIMessage>, targetIndex: Int): Int {
    var index = targetIndex.coerceIn(0, messages.size)

    // 向前查找，直到找到一个安全的位置
    while (index > 0) {
        val prevMessage = messages.getOrNull(index - 1)
        val currentMessage = messages.getOrNull(index)

        // 不能插入到 USER → ASSISTANT(含Tool) 之间
        val isPrevUser = prevMessage?.role == MessageRole.USER
        val isCurrentAssistantWithTools = currentMessage?.role == MessageRole.ASSISTANT
            && currentMessage.getTools().isNotEmpty()

        if (isPrevUser && isCurrentAssistantWithTools) {
            index--
        } else {
            break
        }
    }

    return index
}
