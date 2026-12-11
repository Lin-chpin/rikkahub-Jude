package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import androidx.compose.ui.util.fastForEachIndexed
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant

/**
 * 思考步骤类型，用于分组 Reasoning 和 Tool
 */
sealed interface ThinkingStep {
    data class ReasoningStep(
        val reasoning: UIMessagePart.Reasoning,
    ) : ThinkingStep

    data class ToolStep(
        val tool: UIMessagePart.Tool,
    ) : ThinkingStep
}

/**
 * 消息部分块类型，用于保持渲染顺序
 */
sealed interface MessagePartBlock {
    data class ThinkingBlock(val steps: List<ThinkingStep>) : MessagePartBlock
    data class ContentBlock(val part: UIMessagePart, val index: Int) : MessagePartBlock
    data class NoticeBlock(val message: String) : MessagePartBlock
}

/**
 * 将 parts 分组成 ThinkingBlock 和 ContentBlock
 * 连续的 Reasoning 和 Tool 会被分组到一个 ThinkingBlock 中
 */
fun List<UIMessagePart>.groupMessageParts(): List<MessagePartBlock> {
    val result = mutableListOf<MessagePartBlock>()
    var currentThinkingSteps = mutableListOf<ThinkingStep>()

    fun flushThinkingSteps() {
        if (currentThinkingSteps.isNotEmpty()) {
            result.add(MessagePartBlock.ThinkingBlock(currentThinkingSteps.toList()))
            currentThinkingSteps = mutableListOf()
        }
    }

    this.fastForEachIndexed { index, part ->
        when (part) {
            is UIMessagePart.Reasoning -> {
                if (part.reasoning.isNotBlank()) {
                    currentThinkingSteps.add(ThinkingStep.ReasoningStep(part))
                }
            }

            is UIMessagePart.Tool -> {
                currentThinkingSteps.add(ThinkingStep.ToolStep(part))
            }

            else -> {
                flushThinkingSteps()
                result.add(MessagePartBlock.ContentBlock(part, index))
            }
        }
    }
    flushThinkingSteps()
    return result
}

internal fun List<MessagePartBlock>.forChatDisplay(hideThinkingAndToolCards: Boolean): List<MessagePartBlock> {
    if (!hideThinkingAndToolCards) return this
    return flatMap { block ->
        if (block !is MessagePartBlock.ThinkingBlock) return@flatMap listOf(block)
        block.steps.mapNotNull { step ->
            val tool = (step as? ThinkingStep.ToolStep)?.tool ?: return@mapNotNull null
            // Pending interactions must remain reachable while passive cards are hidden.
            if (!tool.isExecuted && (tool.approvalState == ToolApprovalState.Pending || tool.toolName == "ask_user")) {
                return@mapNotNull MessagePartBlock.ThinkingBlock(listOf(step))
            }
            if (tool.toolName !in setOf(ToolNames.GENERATE_IMAGE, ToolNames.POST_MOMENT) || !tool.isExecuted) {
                return@mapNotNull null
            }
            val output = runCatching {
                JsonInstant.parseToJsonElement(
                    tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                ).jsonObject
            }.getOrNull() ?: return@mapNotNull null
            imageReferenceWarningMessage(tool.toolName, output)?.let(MessagePartBlock::NoticeBlock)
        }
    }
}

internal fun List<UIMessagePart>.hasChatDisplayContent(
    annotations: List<UIMessageAnnotation>,
    hideThinkingAndToolCards: Boolean,
): Boolean {
    val receipts = annotations.filterIsInstance<UIMessageAnnotation.HeartbeatToolCalls>().flatMap { it.calls }
    val grouped = (receipts + this).groupMessageParts()
    return grouped.forChatDisplay(hideThinkingAndToolCards).isNotEmpty() ||
        projectMessageImageStack(grouped) != null
}
