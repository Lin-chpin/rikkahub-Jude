package me.rerere.rikkahub.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.applyTimeReminder
import me.rerere.rikkahub.data.model.CompressionTimeMode
import kotlin.time.Clock

// This projection belongs only to compression requests; persisted messages and chat prefixes stay stable.
internal fun renderConversationCompressionInput(
    messages: List<UIMessage>,
    today: LocalDate = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date,
    speakers: CompressionSpeakers? = null,
    timeMode: CompressionTimeMode = CompressionTimeMode.REAL_TIME,
    audioTranscriptResolver: (String) -> String? = { null },
): String = renderConversationCompressionMessages(
    messages, today, speakers, timeMode, audioTranscriptResolver = audioTranscriptResolver,
).joinToString("\n\n")

internal fun renderConversationCompressionMessages(
    messages: List<UIMessage>,
    today: LocalDate,
    speakers: CompressionSpeakers? = null,
    timeMode: CompressionTimeMode = CompressionTimeMode.REAL_TIME,
    audioTranscriptResolver: (String) -> String? = { null },
): List<String> = renderConversationCompressionMessages(
    messages, today, speakers, timeMode, audioTranscriptResolver,
) { header, body -> header + body }

internal fun <T> renderConversationCompressionMessages(
    messages: List<UIMessage>,
    today: LocalDate,
    speakers: CompressionSpeakers?,
    render: (String, String) -> T,
): List<T> = renderConversationCompressionMessages(
    messages, today, speakers, CompressionTimeMode.REAL_TIME, { null }, render,
)

@Suppress("UNUSED_PARAMETER")
internal fun <T> renderConversationCompressionMessages(
    messages: List<UIMessage>,
    today: LocalDate,
    speakers: CompressionSpeakers?,
    timeMode: CompressionTimeMode = CompressionTimeMode.REAL_TIME,
    audioTranscriptResolver: (String) -> String? = { null },
    render: (String, String) -> T,
): List<T> = buildList {
    val systemReceipts = mutableSetOf<String>()
    // Use the same request-only user anchors as ordinary chat, keeping stored messages intact.
    val projected = if (timeMode == CompressionTimeMode.REAL_TIME) applyTimeReminder(messages) else messages
    for ((index, message) in messages.withIndex()) {
        val originalBody = message.parts.mapNotNull { compressionPartText(it, audioTranscriptResolver) }
            .filter { it.isNotBlank() }.joinToString("\n")
        if (originalBody.isBlank()) continue
        if (message.role == MessageRole.SYSTEM && !systemReceipts.add(originalBody)) continue
        val reminder = projected[index]
        val extraParts = reminder.parts.size - message.parts.size
        // Keep generated anchors in the header so every split of a long utterance retains its time.
        val timeHeader = if (extraParts > 0) buildString {
            if (extraParts == 2) append((reminder.parts.first() as UIMessagePart.Text).text.trim()).append("\n")
            append((reminder.parts.last() as UIMessagePart.Text).text.trim()).append("\n")
        } else ""
        val speaker = when (message.role) {
            MessageRole.USER -> speakers?.userName
            MessageRole.ASSISTANT -> speakers?.assistantName
            else -> null
        } ?: message.role.name
        add(render(timeHeader + "[$speaker]: ", originalBody))
    }
}

@Suppress("DEPRECATION")
private fun compressionPartText(
    part: UIMessagePart,
    audioTranscriptResolver: (String) -> String?,
): String? = when (part) {
    is UIMessagePart.Text -> cleanCompressionSummary(part.text).takeIf { it.isNotBlank() }
    is UIMessagePart.Tool -> toolPlaceholder(part.toolName, executed = part.isExecuted)
    is UIMessagePart.ToolCall -> toolPlaceholder(part.toolName, executed = true)
    is UIMessagePart.ToolResult -> toolPlaceholder(part.toolName, executed = true)
    is UIMessagePart.Image -> "[Image]"
    is UIMessagePart.Audio -> audioTranscriptResolver(part.url)?.takeIf(String::isNotBlank)
        ?.let { "[语音消息] $it" } ?: "[Audio]"
    is UIMessagePart.Video -> "[Video]"
    is UIMessagePart.Document -> "[Document: ${part.fileName.take(100)}]"
    else -> null
}

private val memoryToolNames = setOf("emergent_memory", "memory_tool", "create_memory", "edit_memory", "delete_memory")

private fun toolPlaceholder(name: String, executed: Boolean): String? {
    if (name in memoryToolNames) return null
    val status = if (executed) "已调用，结果已折叠" else "未完成"
    return "[Tool: ${name.take(40)} -> $status]"
}
