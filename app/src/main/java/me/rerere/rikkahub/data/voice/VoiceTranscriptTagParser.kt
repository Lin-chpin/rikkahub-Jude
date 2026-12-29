package me.rerere.rikkahub.data.voice

private const val OPEN_PREFIX = "<voice_transcript"
private val opening = Regex("""<voice_transcript(?=\s|>|$)[^>]*(?:>|\z)""", RegexOption.IGNORE_CASE)
private val closing = Regex("""</voice_transcript\s*>""", RegexOption.IGNORE_CASE)

internal data class VoiceTranscriptRanges(
    val ranges: List<IntRange>,
    val transcript: String?,
    val tagClosed: Boolean,
) {
    // Offsets refer to the original joined text, including hidden parts.
    fun visiblePart(text: String, offset: Int): String {
        if (ranges.none { it.first < offset + text.length && it.last >= offset }) return text
        return buildString {
            var cursor = 0
            for (range in ranges) {
                if (range.first >= offset + text.length) break
                if (range.last < offset) continue
                append(text, cursor, maxOf(0, range.first - offset))
                cursor = minOf(text.length, range.last + 1 - offset)
            }
            append(text, cursor, text.length)
        }
    }
}

internal fun findVoiceTranscriptRemovalRanges(raw: String): VoiceTranscriptRanges {
    val ranges = mutableListOf<IntRange>()
    val transcripts = mutableListOf<String>()
    var cursor = 0
    var closed = false
    var leading = true
    while (cursor < raw.length) {
        val start = opening.find(raw, cursor)
        val index = start?.range?.first ?: raw.lastIndexOf('<').takeIf {
            it >= cursor && raw.length - it < OPEN_PREFIX.length &&
                OPEN_PREFIX.startsWith(raw.substring(it), ignoreCase = true)
        } ?: break
        leading = leading && raw.substring(cursor, index).isBlank()
        val from = if (leading) cursor else index
        val contentStart = start?.let { it.range.last + 1 } ?: raw.length
        val end = closing.find(raw, contentStart)
        if (end == null) {
            ranges += from until raw.length
            break
        }
        closed = true
        raw.substring(contentStart, end.range.first).trim().takeIf { it.isNotEmpty() }?.let(transcripts::add)
        cursor = end.range.last + 1
        if (leading) {
            while (cursor < raw.length && raw[cursor].isWhitespace()) cursor++
        }
        ranges += from until cursor
    }
    return VoiceTranscriptRanges(ranges, transcripts.takeIf { it.isNotEmpty() }?.joinToString("\n"), closed)
}

internal data class VoiceTranscriptExtraction(
    val transcript: String?,
    val visibleText: String,
    val tagClosed: Boolean,
)

internal fun extractVoiceTranscriptTag(raw: String): VoiceTranscriptExtraction {
    val result = findVoiceTranscriptRemovalRanges(raw)
    return VoiceTranscriptExtraction(result.transcript, result.visiblePart(raw, 0), result.tagClosed)
}

internal fun stripVoiceTranscriptTagForDisplay(raw: String): String =
    extractVoiceTranscriptTag(raw).visibleText

internal data class FormattedVoiceTranscript(
    val listeningSense: String?,
    val spokenText: String,
)

private val SENSE_PREFIXES = listOf("听感：", "听感:")
private val SPOKEN_PREFIXES = listOf("原话：", "原话:")

private fun findMatchingCloseParen(text: String, openChar: Char, closeChar: Char): Int {
    var depth = 0
    for (i in text.indices) {
        when (text[i]) {
            openChar -> depth++
            closeChar -> {
                depth--
                if (depth == 0) return i
            }
        }
    }
    return -1
}

private fun String.stripOneOuterParens(): String {
    val trimmed = trim()
    val closeIdx = when {
        trimmed.startsWith('（') -> findMatchingCloseParen(trimmed, '（', '）')
        trimmed.startsWith('(') -> findMatchingCloseParen(trimmed, '(', ')')
        else -> -1
    }
    return if (closeIdx == trimmed.lastIndex && trimmed.length >= 2) {
        trimmed.substring(1, trimmed.length - 1).trim()
    } else {
        trimmed
    }
}

private fun String.removeAnyPrefix(prefixes: List<String>): String? {
    for (prefix in prefixes) {
        if (startsWith(prefix)) return removePrefix(prefix)
    }
    return null
}

/**
 * Formats stored voice transcript text for bubble display:
 * removes "听感：" / "原话：" labels, wraps listening sense in Chinese parentheses,
 * and separates it from the spoken text.
 */
internal fun formatVoiceTranscriptForDisplay(raw: String): FormattedVoiceTranscript {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) {
        return FormattedVoiceTranscript(listeningSense = null, spokenText = "")
    }

    val lines = trimmed.lines()
    val hasStructuredLabel = lines.any { line ->
        val start = line.trimStart()
        start.removeAnyPrefix(SENSE_PREFIXES) != null || start.removeAnyPrefix(SPOKEN_PREFIXES) != null
    }
    if (hasStructuredLabel) {
        val senses = mutableListOf<String>()
        val spokenLines = mutableListOf<String>()
        var inSpoken = false
        for (line in lines) {
            val start = line.trimStart()
            val senseValue = start.removeAnyPrefix(SENSE_PREFIXES)
            val spokenValue = start.removeAnyPrefix(SPOKEN_PREFIXES)
            when {
                senseValue != null -> {
                    inSpoken = false
                    val cleaned = senseValue.stripOneOuterParens()
                    if (cleaned.isNotEmpty()) {
                        senses += "（$cleaned）"
                    }
                }
                spokenValue != null -> {
                    inSpoken = true
                    spokenLines.add(spokenValue.trim())
                }
                inSpoken -> spokenLines.add(line)
            }
        }
        val spoken = spokenLines.joinToString("\n").trim()
        return FormattedVoiceTranscript(listeningSense = senses.joinToString("\n").ifEmpty { null }, spokenText = spoken)
    }

    // Legacy single-line format fallback: "（语气描述）说的话" or "(语气描述)说的话"
    val closeIdx = when {
        trimmed.startsWith('（') -> findMatchingCloseParen(trimmed, '（', '）')
        trimmed.startsWith('(') -> findMatchingCloseParen(trimmed, '(', ')')
        else -> -1
    }
    if (closeIdx > 1) {
        val inner = trimmed.substring(1, closeIdx).trim()
        val remainder = trimmed.substring(closeIdx + 1).trim()
        if (inner.isNotEmpty() && remainder.isNotEmpty()) {
            return FormattedVoiceTranscript(
                listeningSense = "（$inner）",
                spokenText = remainder,
            )
        }
    }

    return FormattedVoiceTranscript(listeningSense = null, spokenText = trimmed)
}
