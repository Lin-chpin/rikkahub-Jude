package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CompressionTimeMode
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

internal fun Conversation.withInitialCompressionTimeMode(assistant: Assistant): Conversation = copy(
    compressionTimeMode = assistant.defaultCompressionTimeMode ?: CompressionTimeMode.REAL_TIME,
    compressionTimeModeConfirmed = assistant.defaultCompressionTimeMode != null,
    autoCompressConfig = null,
)

internal fun Settings.withAssistantCompressionTimeDefault(
    assistantId: Uuid,
    mode: CompressionTimeMode,
): Settings = copy(assistants = assistants.map {
    if (it.id == assistantId) it.copy(defaultCompressionTimeMode = mode, enableTimeReminder = mode == CompressionTimeMode.REAL_TIME) else it
})

internal fun Settings.updateAssistantCompressionTimeDefault(
    assistantId: Uuid,
    mode: CompressionTimeMode,
    rememberForAssistant: Boolean,
): Settings = if (rememberForAssistant) {
    withAssistantCompressionTimeDefault(assistantId, mode)
} else {
    copy(assistants = assistants.map {
        if (it.id == assistantId && it.defaultCompressionTimeMode == mode) {
            it.copy(defaultCompressionTimeMode = null)
        } else it
    })
}

// A request-local copy keeps one conversation's time mode from changing its siblings.
internal fun Assistant.withConversationTimeMode(mode: CompressionTimeMode): Assistant =
    copy(enableTimeReminder = mode == CompressionTimeMode.REAL_TIME)

internal fun Conversation.withCompressionTimeMode(mode: CompressionTimeMode): Conversation =
    copy(compressionTimeMode = mode, compressionTimeModeConfirmed = true)

internal fun newExternalConversation(id: Uuid, assistant: Assistant): Conversation =
    Conversation.ofId(id, assistant.id).copy(title = assistant.name.ifBlank { "AI" })
        .withInitialCompressionTimeMode(assistant)
