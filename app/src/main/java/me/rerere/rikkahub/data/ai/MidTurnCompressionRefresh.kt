package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage

data class MidTurnCompressionRefresh(
    val stablePrefix: List<UIMessage>,
    val conversationContextSummary: String?,
    val conversationUsageContextVersion: String?,
    val voiceCallSummaryPrompt: String? = null,
    val mcpTaskSummaryPrompt: String? = null,
)
