package me.rerere.ai.ui

import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import kotlin.uuid.Uuid

@Serializable
data class MessageQuote(
    val sourceConversationId: Uuid? = null,
    val sourceNodeId: Uuid? = null,
    val sourceMessageId: Uuid? = null,
    val sourceRole: MessageRole? = null,
    val bodySnapshot: String,
    val excerpt: String? = null,
    val sourceCreatedAt: String? = null,
    val version: Int = 1,
)
