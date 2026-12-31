package me.rerere.rikkahub.ui.components.message

// A reply has one translation even when stickers or tools split its text into several runs.
// Fall back to the whole reply if a model merged paragraphs or a run exceeded the bubble limit.
internal fun alignInlineTranslation(
    plans: Map<Pair<Int, Int>, List<AssistantTextSegment>>,
    translation: String?,
): Map<Pair<Int, Int>, Map<Int, String>>? {
    if (translation == null || plans.isEmpty() || plans.values.any { it.isEmpty() }) return null
    val paragraphs = translation.splitAssistantTextSegments().filterIsInstance<AssistantTextSegment.Paragraph>()
    if (paragraphs.isEmpty()) return null
    var next = 0
    val aligned = plans.mapValues { (_, segments) ->
        buildMap {
            segments.forEachIndexed { index, segment ->
                if (segment is AssistantTextSegment.Paragraph) {
                    val translated = paragraphs.getOrNull(next++) ?: return null
                    put(index, translated.text)
                }
            }
        }
    }
    return aligned.takeIf { next == paragraphs.size }
}
