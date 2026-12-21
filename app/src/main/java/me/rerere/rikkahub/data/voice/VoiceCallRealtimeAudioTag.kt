package me.rerere.rikkahub.data.voice

private val voiceCallRealtimeAudioTagRegex = Regex("""\[[^\]\r\n]{1,80}]""")

internal fun String.withoutIncompleteVoiceCallAudioTag(): String {
    val opening = lastIndexOf('[')
    if (opening > lastIndexOf(']')) return substring(0, opening)

    // Only hold prefixes of known MiniMax tags. Parentheses can also contain spoken text.
    val round = lastIndexOf('(')
    if (round > lastIndexOf(')')) {
        val tail = substring(round + 1)
        if (VoiceCallAudioTag.entries.any { it.word.startsWith(tail, ignoreCase = true) }) {
            return substring(0, round)
        }
    }
    return this
}

internal fun String.withoutFlexibleVoiceCallAudioTags(): String =
    replace(voiceCallRealtimeAudioTagRegex, "")

internal fun String.flexibleVoiceCallAudioTags(): List<String> =
    voiceCallRealtimeAudioTagRegex.findAll(this).map { it.value }.toList()

private val miniMaxDisplayTag by lazy {
    val tags = VoiceCallAudioTag.entries.joinToString("|") {
        Regex.escape(VoiceCallAudioTagFormat.MINIMAX_SPEECH_2_8.render(it.word))
    }
    Regex("""(?:$tags)(?:[ \t]*[，,])?""", RegexOption.IGNORE_CASE)
}
private val displaySpaces = Regex("""[ \t]{2,}""")

/** Apply only to voice transcripts after audio alignment. Brackets in ordinary chat are literal. */
internal fun String.stripVoiceCallAudioTagsForDisplay(streaming: Boolean = false): String {
    val complete = if (streaming) withoutIncompleteVoiceCallAudioTag() else this
    return complete.withoutFlexibleVoiceCallAudioTags()
        .replace(miniMaxDisplayTag, "")
        .lineSequence()
        .map { it.trim().replace(displaySpaces, " ") }
        .filter { it.isNotEmpty() }
        .joinToString("\n")
}
