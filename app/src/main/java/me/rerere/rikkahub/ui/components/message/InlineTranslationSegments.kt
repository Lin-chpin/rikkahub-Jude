package me.rerere.rikkahub.ui.components.message

private val translationNumber = Regex("""(?m)^[ \t]*\[(\d+)](?=\s|$)[ \t]*""")
private val paragraphBreak = Regex("""\n[ \t]*\n[ \t\n]*""")
private val ignoredText = Regex("""`+[^`]*`+|(?i:https?://)[^\s，。！？、；）]+""")
private val foreignLetter = Regex("""[\p{L}&&[^\p{IsHan}]]""")
private val han = Regex("""\p{IsHan}""")
private val nonLatinLetter = Regex("""[\p{L}&&[^\p{IsHan}\p{IsLatin}]]""")
private val consecutiveWords = Regex("""(?<!$foreignLetter)$foreignLetter+\s+$foreignLetter+""")

private data class SourceParagraph(val run: Pair<Int, Int>, val index: Int, val text: String) {
    private val prose = ignoredText.replace(text, " ")
    private val letters = foreignLetter.findAll(prose).count()
    val foreign = letters > 0
    val sentence = foreign && (
        letters >= 2 * han.findAll(prose).count() ||
            consecutiveWords.containsMatchIn(prose) ||
            nonLatinLetter.findAll(prose).take(2).count() == 2
    )
}

internal fun formatFallbackInlineTranslation(translation: String): String =
    translationNumber.replace(translation, "").trim()

internal fun alignInlineTranslation(
    layout: AssistantBubbleLayout,
    translation: String?,
): Map<Pair<Int, Int>, Map<Int, String>>? {
    if (translation == null || layout.overflow.isEmpty()) return alignInlineTranslation(layout.segments, translation)
    // Text beyond the bubble cap still renders, but has no separate switch.
    val complete = layout.segments.mapValues { (run, segments) ->
        layout.overflow[run]?.splitAssistantTextSegments() ?: segments
    }
    return alignInlineTranslation(complete, translation)?.takeIf { it.isEmpty() }
}

// Null offers the collapsed translation. An empty map suppresses spurious translations of Chinese text.
internal fun alignInlineTranslation(
    plans: Map<Pair<Int, Int>, List<AssistantTextSegment>>,
    translation: String?,
): Map<Pair<Int, Int>, Map<Int, String>>? {
    if (translation == null || plans.isEmpty() || plans.values.any { it.isEmpty() }) return null
    var merged = false
    val source = buildList<SourceParagraph> {
        for ((run, segments) in plans) {
            segments.forEachIndexed { index, segment ->
                if (segment !is AssistantTextSegment.Paragraph) return@forEachIndexed
                // At the bubble limit, a run's final paragraph may also contain code or other bubbles.
                if (index == segments.lastIndex && segment.text.any { it == '\n' || it == '\r' }) {
                    val parts = segment.text.splitAssistantTextSegments()
                    if (parts.size > 1 || parts.single() !is AssistantTextSegment.Paragraph) {
                        merged = true
                        parts.filterIsInstance<AssistantTextSegment.Paragraph>().forEach {
                            add(SourceParagraph(run, index, it.text))
                        }
                        return@forEachIndexed
                    }
                }
                add(SourceParagraph(run, index, segment.text))
            }
        }
    }
    val allForeign = source.filter { it.foreign }
    if (allForeign.isEmpty()) return emptyMap()
    if (merged) return null
    val sentenceForeign = allForeign.filter { it.sentence }
    val aligned = mutableMapOf<Pair<Int, Int>, MutableMap<Int, String>>()
    fun attach(paragraph: SourceParagraph, text: String) {
        if (paragraph.foreign && text.isNotBlank() && text != paragraph.text.trim()) {
            aligned.getOrPut(paragraph.run) { mutableMapOf() }[paragraph.index] = text
        }
    }

    // Stored replies may number all text bubbles. Trust only a complete set of valid, distinct targets.
    val markers = translationNumber.findAll(translation).toList()
    val numbered = markers.mapIndexed { index, match ->
        val number = match.groupValues[1].toIntOrNull()
        val target = number?.let { source.getOrNull(it - 1) }
        val end = markers.getOrNull(index + 1)?.range?.first ?: translation.length
        target to translation.substring(match.range.last + 1, end).trim()
    }
    if (numbered.isNotEmpty() && translation.take(markers.first().range.first).isBlank() &&
        numbered.all { (target, text) -> target?.foreign == true && text.isNotBlank() } &&
        numbered.distinctBy { it.first }.size == numbered.size
    ) {
        numbered.forEach { (target, text) -> attach(requireNotNull(target), text) }
        return aligned.ifEmpty { null }
    }

    // A bad number invalidates the numbering, not the translation. Old entries can be one line apart.
    val paragraphs = translationNumber.replace(translation, "\n\n").trim()
        .replace("\r\n", "\n").replace('\r', '\n').split(paragraphBreak)
    fun targets(count: Int) = when (count) {
        sentenceForeign.size -> sentenceForeign
        allForeign.size -> allForeign
        source.size -> source
        else -> null
    }

    // Some older replies copied the final Chinese paragraphs after the translated text.
    var count = paragraphs.size
    while (targets(count) == null) {
        val tail = source.getOrNull(source.lastIndex - (paragraphs.size - count)) ?: return null
        if (count == 0 || tail.foreign || tail.text.trim() != paragraphs[count - 1].trim()) return null
        count--
    }
    targets(count)?.forEachIndexed { index, paragraph -> attach(paragraph, paragraphs[index].trim()) }
    return aligned.ifEmpty { null }
}
