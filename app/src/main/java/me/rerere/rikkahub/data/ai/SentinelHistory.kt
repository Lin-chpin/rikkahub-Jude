package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.repository.isLocalSentinelCapture

internal fun UIMessage.withoutSentinelCaptures(): UIMessage {
    val filtered = parts.withoutCaptureParts()
    return if (filtered === parts) this else copy(parts = filtered)
}

private fun List<UIMessagePart>.withoutCaptureParts(): List<UIMessagePart> {
    var filtered: MutableList<UIMessagePart>? = null
    for (index in indices) {
        val part = this[index]
        when (part) {
            is UIMessagePart.Image -> {
                if (!isLocalSentinelCapture(part.url)) continue
                // An image-only tool result must stay executed, even when the image is omitted.
                if (filtered == null) filtered = toMutableList()
                filtered[index] = UIMessagePart.Text("[Local screenshot omitted]")
            }
            is UIMessagePart.Tool -> {
                val output = part.output.withoutCaptureParts()
                if (output !== part.output) {
                    if (filtered == null) filtered = toMutableList()
                    filtered[index] = part.copy(output = output)
                }
            }
            else -> Unit
        }
    }
    return filtered ?: this
}
