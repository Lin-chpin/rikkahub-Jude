package me.rerere.rikkahub.data.voice

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

private const val VOICE_CALL_METADATA_KEY = "voiceCallAudioTags"
private const val LEGACY_VOICE_CALL_METADATA_KEY = "elevenLabsV3VoiceCall"
private const val SPEECH_TEXT_KEY = "speechText"
private const val DISPLAY_TEXT_KEY = "displayText"

private val legacyBracketedAudioTagRegex = Regex("""\[([A-Za-z][A-Za-z0-9 ,.'!?-]{0,78})][ \t]*""")
private val legacyAudioDirectionKeywords = setOf(
    "whisper", "quiet", "soft", "chuckle", "sigh", "nervous", "playful", "hesitant",
    "whiny", "flustered", "tired", "wistful", "calm", "cheerful", "excited", "sad",
    "surprised", "questioning",
    "pause", "rushed", "drawn", "emphasized", "laugh", "throat", "speaking", "voice",
    "smile", "warmly", "gently", "loudly", "slowly",
)

internal fun UIMessage.voiceCallSpeechTextOrPlainText(): String {
    return voiceCallMetadataText(SPEECH_TEXT_KEY) ?: toText()
}

internal fun UIMessage.voiceCallDisplayTextOrPlainText(): String {
    return voiceCallMetadataText(DISPLAY_TEXT_KEY)
        ?: voiceCallMetadataText(SPEECH_TEXT_KEY)
        ?: toText()
}

private fun UIMessage.voiceCallMetadataText(key: String): String? =
    parts.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull { part ->
        fun read(name: String): String? {
            val metadata = part.metadata?.get(name) as? JsonObject ?: return null
            return (metadata[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        }
        read(VOICE_CALL_METADATA_KEY) ?: read(LEGACY_VOICE_CALL_METADATA_KEY)
    }

internal fun UIMessage.withoutVoiceCallAudioTagsForNormalContext(): UIMessage {
    if (role != MessageRole.ASSISTANT) return this
    // Materialized voice replies mirror spoken text into Text parts for local search/copy,
    // which would teach the LLM on later turns to repeat voice tool calls in plain text.
    val omitMaterializedVoiceReplyText =
        chatVoiceReply() != null &&
            hasChatVoiceReplyTool() &&
            !hasChatVoiceReplyToolError()
    val projectedParts = if (omitMaterializedVoiceReplyText) {
        parts.filterNot { it is UIMessagePart.Text }
    } else {
        parts
    }
    return copy(parts = projectedParts.map { it.withoutVoiceCallAudioTagData() })
}

internal fun List<UIMessagePart>.withoutVoiceCallAudioTagsForChatDisplay(): List<UIMessagePart> {
    return map { it.withoutVoiceCallAudioTagData() }
}

private fun UIMessagePart.withoutVoiceCallAudioTagData(cleanPace: Boolean = true): UIMessagePart {
    return when (this) {
        is UIMessagePart.Text -> copy(
            text = text.stripKnownVoiceCallAudioTags().let { if (cleanPace) it.withoutLeakedVoicePace() else it },
            metadata = metadata?.withoutVoiceCallMetadata(),
        )

        is UIMessagePart.Tool -> copy(
            output = output.map { it.withoutVoiceCallAudioTagData(cleanPace = false) },
            metadata = metadata?.withoutVoiceCallMetadata(),
        )

        else -> this
    }
}

private fun JsonObject.withoutVoiceCallMetadata(): JsonObject? {
    return JsonObject(this - VOICE_CALL_METADATA_KEY - LEGACY_VOICE_CALL_METADATA_KEY)
        .takeIf { it.isNotEmpty() }
}

internal fun splitVoiceCallAudioTaggingSegments(text: String): List<String> {
    val segments = mutableListOf<String>()
    var start = 0
    var index = 0
    while (index < text.length) {
        if (text[index] == '.' && text.getOrNull(index + 1) == '.') {
            while (index < text.length && text[index] == '.') index++
            continue
        }
        if (text[index].isVoiceCallAudioTagSegmentBoundary()) {
            var endExclusive = index + 1
            while (endExclusive < text.length && text[endExclusive].isVoiceCallAudioTagSegmentBoundary()) {
                endExclusive++
            }
            text.substring(start, endExclusive).trim().takeIf { it.isNotBlank() }?.let(segments::add)
            start = endExclusive
            index = endExclusive
        } else {
            index++
        }
    }
    text.substring(start).trim().takeIf { it.isNotBlank() }?.let(segments::add)
    return segments.ifEmpty { listOf(text.trim()) }.filter { it.isNotBlank() }
}

private fun Char.isVoiceCallAudioTagSegmentBoundary(): Boolean {
    return this == '。' || this == '.' || this == '！' || this == '？' || this == '!' || this == '?' ||
        this == '；' || this == ';' || this == '\n'
}

private fun String.stripKnownVoiceCallAudioTags(): String {
    var result = this
    VoiceCallAudioTag.entries.forEach { tag ->
        VoiceCallAudioTagFormat.entries.forEach { format ->
            result = result.replace(
                Regex(
                    Regex.escape(format.render(tag.word)) + """[ \t]*(?:[，,][ \t]*)?""",
                    RegexOption.IGNORE_CASE,
                ),
                "",
            )
        }
    }
    return result.replace(legacyBracketedAudioTagRegex) { match ->
        val direction = match.groupValues[1].lowercase()
        if (legacyAudioDirectionKeywords.any(direction::contains)) "" else match.value
    }
}
