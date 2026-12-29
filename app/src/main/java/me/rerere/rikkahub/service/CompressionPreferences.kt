package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.data.model.CompressionTimeMode
import me.rerere.rikkahub.data.model.Conversation

// A fresh revision supersedes even overrides in unloaded or concurrently open chats.
// Legacy configs have neither a window nor a revision and keep their original scope.
internal fun Assistant.compressionFor(chat: Conversation): AutoCompressConfig? {
    val local = chat.autoCompressConfig
    val defaults = autoCompressConfig
    return when {
        local?.timeMode != null && local.defaultsRevision == defaults?.defaultsRevision -> local
        defaults?.defaultsRevision != null -> defaults
        allowConversationSystemPrompt -> local?.takeIf { it.defaultsRevision == null }
        else -> defaults
    }
}

internal fun AutoCompressConfig?.isCompleteForCompression(): Boolean =
    this?.timeMode != null && (contextTokens ?: 0) > 0 && (triggerTokens ?: 0) > 0 && keepRecentMessages > 0

internal fun Assistant.hasCompleteCompressionFor(chat: Conversation): Boolean =
    compressionFor(chat).isCompleteForCompression()

internal fun Assistant.inheritedCompressionRevision(chat: Conversation): Uuid? {
    val defaults = autoCompressConfig ?: return null
    // Older clients copied the entire default into each new conversation.
    return defaults.defaultsRevision?.takeIf { defaults.isCompleteForCompression() && compressionFor(chat) == defaults }
}

internal fun Conversation.withInheritedCompression(assistantId: Uuid, config: AutoCompressConfig): Conversation {
    check(this.assistantId == assistantId)
    return withCompressionTimeMode(requireNotNull(config.timeMode)).copy(autoCompressConfig = null)
}

internal fun Settings.withoutCompressionDefaults(assistantId: Uuid, revision: Uuid): Settings {
    check(assistants.any { it.id == assistantId && it.autoCompressConfig?.defaultsRevision == revision })
    return copy(assistants = assistants.map {
        if (it.id != assistantId) it else it.copy(autoCompressConfig = null, defaultCompressionTimeMode = null)
    })
}

internal fun Conversation.withEffectiveTime(assistant: Assistant?): Conversation {
    val mode = assistant?.compressionFor(this)?.timeMode ?: return this
    return if (compressionTimeModeConfirmed && compressionTimeMode == mode) this else withCompressionTimeMode(mode)
}

internal fun Conversation.withLocalCompression(assistant: Assistant, config: AutoCompressConfig): Conversation {
    check(assistant.id == assistantId)
    return withCompressionTimeMode(requireNotNull(config.timeMode)).copy(
        autoCompressConfig = config.copy(defaultsRevision = assistant.autoCompressConfig?.defaultsRevision),
    )
}

internal fun Settings.withCompressionDefaults(assistantId: Uuid, config: AutoCompressConfig): Settings {
    val mode = requireNotNull(config.timeMode)
    check(assistants.any { it.id == assistantId })
    return copy(assistants = assistants.map {
        if (it.id != assistantId) it else it.copy(
            autoCompressConfig = config.copy(defaultsRevision = Uuid.random()),
            defaultCompressionTimeMode = mode,
            enableTimeReminder = mode == CompressionTimeMode.REAL_TIME,
        )
    })
}
