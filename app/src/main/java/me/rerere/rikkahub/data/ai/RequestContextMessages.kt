package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.SYSTEM_PROMPT_DYNAMIC_SECTION
import me.rerere.ai.ui.SYSTEM_PROMPT_SECTION_METADATA_KEY
import me.rerere.ai.core.MessageRole
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun List<UIMessage>.withChatRequestContext(
    userContext: String?,
    systemContext: String?,
    audioPrompt: String?,
    translationPrompt: String?,
    useGptChatPrefix: Boolean,
): List<UIMessage> {
    if (!useGptChatPrefix) {
        val text = listOfNotNull(userContext?.takeIf { it.isNotBlank() }, audioPrompt, translationPrompt)
            .joinToString("\n\n")
        return withRuntimeUserContext(text).withRuntimeContextInstruction(systemContext)
    }
    val instructions = listOfNotNull(systemContext, audioPrompt, translationPrompt).joinToString("\n\n")
    return withRuntimeUserContext(userContext).withRuntimeContextInstruction(instructions)
}

// Captured call frames belong to this request, never to the persisted user message.
internal fun List<UIMessage>.withRequestMessageParts(parts: List<UIMessagePart>): List<UIMessage> {
    if (parts.isEmpty()) return this
    val userIndex = indexOfLast { it.role == MessageRole.USER }
    require(userIndex >= 0) { "当前请求没有可附加画面的用户消息" }
    return mapIndexed { index, message ->
        if (index == userIndex) message.copy(parts = message.parts + parts) else message
    }
}

internal suspend fun List<UIMessagePart>.onlyWhile(enabled: suspend () -> Boolean): List<UIMessagePart> =
    if (isEmpty() || enabled()) this else emptyList()

// Transient per-turn runtime instructions attach to a request-only copy of the last USER message
// so prior history and tool-continuation prefixes stay cacheable without mutating stored messages.
internal fun List<UIMessage>.withRuntimeUserContext(text: String?): List<UIMessage> {
    if (text.isNullOrBlank()) return this
    val userIndex = indexOfLast { it.role == MessageRole.USER }
    if (userIndex < 0) return withRuntimeContextInstruction(text)
    return mapIndexed { index, message ->
        if (index == userIndex) {
            message.copy(parts = message.parts + UIMessagePart.Text(text))
        } else {
            message
        }
    }
}

private const val GPT_DEPTH_GUIDANCE = "gpt_depth_guidance"

internal fun List<UIMessage>.withRuntimeContextInstruction(
    text: String?,
    depthGuidance: Boolean = false,
): List<UIMessage> {
    if (text.isNullOrBlank()) return this
    val instruction = UIMessage(
        role = MessageRole.SYSTEM,
        parts = listOf(UIMessagePart.Text(
            text = text,
            metadata = buildJsonObject {
                put(SYSTEM_PROMPT_SECTION_METADATA_KEY, SYSTEM_PROMPT_DYNAMIC_SECTION)
                if (depthGuidance) put(GPT_DEPTH_GUIDANCE, true)
            },
        )),
    )
    // 深度提示需要先经过占位符和模板转换。后续的引用协议和运行时指令插在它前面。
    val last = lastOrNull()
    val tail = last?.parts?.singleOrNull() as? UIMessagePart.Text
    return if (last?.role == MessageRole.SYSTEM && tail?.metadata?.containsKey(GPT_DEPTH_GUIDANCE) == true) {
        toMutableList().apply { add(lastIndex, instruction) }
    } else this + instruction
}
