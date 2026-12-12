package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.ChatVoiceReplySegmentType
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.data.voice.withoutFlexibleVoiceCallAudioTags
import java.util.Locale

@Composable
internal fun ChatVoiceReplyContent(
    message: UIMessage,
    reply: UIMessageAnnotation.ChatVoiceReply,
    assistant: Assistant?,
    loading: Boolean,
    onTtsSpeak: ((String) -> Unit)?,
    onTranslateSegment: ((UIMessage, Int, String, Locale) -> Unit)?,
    onClearSegmentTranslation: ((UIMessage, Int) -> Unit)?,
) {
    val imessageStyle = LocalSettings.current.displaySetting.imessageChatStyle
    Column(
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(if (imessageStyle) 5.dp else 8.dp),
    ) {
        reply.segments.forEachIndexed { index, segment ->
            when (segment.type) {
                ChatVoiceReplySegmentType.TEXT -> {
                    ChatVoiceReplyTextSegment(
                        text = segment.text,
                        assistant = assistant,
                        loading = loading,
                        onTtsSpeak = onTtsSpeak,
                        hasTail = index == reply.segments.lastIndex,
                    )
                }

                ChatVoiceReplySegmentType.VOICE -> ChatVoiceMessageBubble(
                    segment = segment,
                    hasTail = index == reply.segments.lastIndex,
                    onTranslate = onTranslateSegment?.let { callback ->
                        { locale -> callback(message, index, segment.text.withoutFlexibleVoiceCallAudioTags(), locale) }
                    },
                    onClearTranslation = onClearSegmentTranslation?.let { callback ->
                        { callback(message, index) }
                    },
                )
            }
        }
    }
}
