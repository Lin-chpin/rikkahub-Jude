package me.rerere.rikkahub.data.voice

private const val OPEN_TAG = "<voice_transcript>"
private const val CLOSE_TAG = "</voice_transcript>"

// Emotion markers can contain their own angle brackets before the transcript.
internal fun voiceCallTranscriptStart(raw: String): Int {
    val complete = raw.indexOf(OPEN_TAG)
    if (complete >= 0) return complete
    val partial = raw.lastIndexOf('<')
    return if (partial >= 0 && raw.length - partial < OPEN_TAG.length &&
        OPEN_TAG.startsWith(raw.substring(partial))
    ) partial else -1
}

internal data class VoiceTranscriptExtraction(
    val transcript: String?,
    val visibleText: String,
    val tagClosed: Boolean,
)

/**
 * Extracts a leading <voice_transcript>...</voice_transcript> tag emitted by an omnimodal model.
 * While streaming an unclosed leading tag, visibleText stays empty so raw markup never flickers.
 */
internal fun extractVoiceTranscriptTag(raw: String): VoiceTranscriptExtraction {
    val trimmedStart = raw.trimStart()
    if (trimmedStart.isEmpty()) {
        return VoiceTranscriptExtraction(transcript = null, visibleText = raw, tagClosed = false)
    }
    if (trimmedStart.startsWith(OPEN_TAG)) {
        val closeIndex = trimmedStart.indexOf(CLOSE_TAG, startIndex = OPEN_TAG.length)
        if (closeIndex < 0) {
            return VoiceTranscriptExtraction(transcript = null, visibleText = "", tagClosed = false)
        }
        val transcript = trimmedStart.substring(OPEN_TAG.length, closeIndex).trim().takeIf { it.isNotEmpty() }
        val remainder = trimmedStart.substring(closeIndex + CLOSE_TAG.length).trimStart('\r', '\n', ' ')
        return VoiceTranscriptExtraction(transcript = transcript, visibleText = remainder, tagClosed = true)
    }
    // Partial opening tag prefix while streaming (e.g. "<voice_").
    if (OPEN_TAG.startsWith(trimmedStart)) {
        return VoiceTranscriptExtraction(transcript = null, visibleText = "", tagClosed = false)
    }
    return VoiceTranscriptExtraction(transcript = null, visibleText = raw, tagClosed = false)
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
        var sense: String? = null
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
                        sense = "（$cleaned）"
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
        return FormattedVoiceTranscript(listeningSense = sense, spokenText = spoken)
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
