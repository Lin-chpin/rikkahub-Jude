package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.ChatVoiceReplySegment
import me.rerere.ai.ui.ChatVoiceReplySegmentType
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.data.model.Assistant

@Composable
internal fun ChatVoiceReplyPendingContent(
    textSegments: List<ChatVoiceReplySegment>,
    assistant: Assistant?,
    loading: Boolean,
    onTtsSpeak: ((String) -> Unit)?,
) {
    val imessageStyle = LocalSettings.current.displaySetting.imessageChatStyle
    val visibleSegments = textSegments.filter { it.type == ChatVoiceReplySegmentType.TEXT }
    Column(
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(if (imessageStyle) 5.dp else 8.dp),
    ) {
        visibleSegments.forEachIndexed { index, segment ->
            ChatVoiceReplyTextSegment(
                text = segment.text,
                assistant = assistant,
                loading = loading,
                onTtsSpeak = onTtsSpeak,
                hasTail = index == visibleSegments.lastIndex,
            )
        }
    }
}
