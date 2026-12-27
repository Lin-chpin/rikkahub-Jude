package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.components.ui.StickerImage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.stickerMarker
import me.rerere.rikkahub.ui.components.ui.StickerPreview

internal data class StickerSegment(val text: String, val url: String? = null)

internal fun projectStickers(parts: List<MessagePartBlock>, annotations: List<UIMessageAnnotation>): Map<Int, List<StickerSegment>> {
    val remaining = annotations.filterIsInstance<UIMessageAnnotation.Sticker>().associateBy { it.ordinal }
    if (remaining.isEmpty()) return emptyMap()
    var ordinal = 0
    return buildMap {
        for (block in parts.filterIsInstance<MessagePartBlock.ContentBlock>()) {
            val text = (block.part as? UIMessagePart.Text)?.text ?: continue
            var cursor = 0
            val segments = mutableListOf<StickerSegment>()
            for (match in stickerMarker.findAll(text)) {
                val binding = remaining[ordinal++]?.takeIf { it.label == match.value } ?: continue
                if (cursor < match.range.first) segments += StickerSegment(text.substring(cursor, match.range.first))
                segments += StickerSegment(binding.label, binding.url)
                cursor = match.range.last + 1
            }
            if (cursor == 0) continue
            if (cursor < text.length) segments += StickerSegment(text.substring(cursor))
            put(block.index, segments)
        }
    }
}

@Composable
internal fun StickerContent(
    segments: List<StickerSegment>,
    isUser: Boolean,
    imessageStyle: Boolean,
    onQuote: (() -> Unit)? = null,
    renderText: @Composable (Int, String) -> Unit,
) {
    Column(
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(if (imessageStyle) 5.dp else 8.dp),
    ) {
        for ((index, segment) in segments.withIndex()) {
            val url = segment.url
            if (url == null) {
                if (segment.text.isNotBlank()) {
                    renderText(index, segment.text)
                }
                continue
            }
            var preview by remember(url) { mutableStateOf(false) }
            var failed by remember(url) { mutableStateOf(false) }
            StickerImage(
                url = url, description = segment.text, contentScale = ContentScale.Fit,
                modifier = Modifier.size(128.dp)
                    .clip(RoundedCornerShape(12.dp)).bubbleClicks({ preview = true }, onQuote),
                onLoaded = { failed = !it },
            )
            if (failed) Text(segment.text, modifier = Modifier.bubbleClicks(null, onQuote))
            if (preview) StickerPreview(url) { preview = false }
        }
    }
}
