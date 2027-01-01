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
    val image: ImageQuoteRef? = null,
)

/** Relative to the original message. Never store a local path or a tool's temporary token here. */
@Serializable
data class ImageQuoteRef(
    val partIndex: Int,
    val toolOutputIndex: Int? = null,
    val toolCallId: String? = null,
    val fingerprint: String,
    val ordinal: Int,
    val reviewed: Boolean = false,
    val contentDigest: String? = null,
)
