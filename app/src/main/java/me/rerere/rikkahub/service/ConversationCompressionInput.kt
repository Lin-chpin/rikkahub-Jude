package me.rerere.rikkahub.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.time.Clock

// This projection belongs only to compression requests; persisted messages and chat prefixes stay stable.
internal fun renderConversationCompressionInput(
    messages: List<UIMessage>,
    today: LocalDate = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date,
    speakers: CompressionSpeakers? = null,
): String = renderConversationCompressionMessages(messages, today, speakers).joinToString("\n\n")

internal fun renderConversationCompressionMessages(
    messages: List<UIMessage>,
    today: LocalDate,
    speakers: CompressionSpeakers? = null,
): List<String> = renderConversationCompressionMessages(messages, today, speakers) { header, body -> header + body }

internal fun <T> renderConversationCompressionMessages(
    messages: List<UIMessage>,
    today: LocalDate,
    speakers: CompressionSpeakers?,
    render: (String, String) -> T,
): List<T> = buildList {
    val systemReceipts = mutableSetOf<String>()
    for (message in messages) {
        val body = message.parts.mapNotNull(::compressionPartText).filter { it.isNotBlank() }.joinToString("\n")
        if (body.isBlank()) continue
        if (message.role == MessageRole.SYSTEM && !systemReceipts.add(body)) continue
        val date = message.createdAt.date
        val days = date.daysUntil(today)
        val label = when (days) {
            0 -> "今天"
            1 -> "昨天"
            in 2..Int.MAX_VALUE -> "${days}天前"
            else -> "${-days}天后"
        }
        val speaker = when (message.role) {
            MessageRole.USER -> speakers?.userName
            MessageRole.ASSISTANT -> speakers?.assistantName
            else -> null
        } ?: message.role.name
        add(render("[$label $date]\n[$speaker]: ", body))
    }
}

@Suppress("DEPRECATION")
private fun compressionPartText(part: UIMessagePart): String? = when (part) {
    is UIMessagePart.Text -> cleanCompressionSummary(part.text).takeIf { it.isNotBlank() }
    is UIMessagePart.Tool -> toolExcerpt(part.toolName,
        part.output.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text })
    is UIMessagePart.ToolCall -> toolExcerpt(part.toolName, "pending")
    is UIMessagePart.ToolResult -> toolExcerpt(part.toolName, part.content.toString())
    is UIMessagePart.Image -> "[Image]"
    is UIMessagePart.Audio -> "[Audio]"
    is UIMessagePart.Video -> "[Video]"
    is UIMessagePart.Document -> "[Document: ${part.fileName.take(100)}]"
    else -> null
}

private val memoryToolNames = setOf("emergent_memory", "memory_tool", "create_memory", "edit_memory", "delete_memory")

private fun toolExcerpt(name: String, output: String): String? {
    if (name in memoryToolNames) return null
    return "[Tool: ${name.take(40)} -> ${output.take(800).replace(Regex("\\s+"), " ").take(140)}]"
}
