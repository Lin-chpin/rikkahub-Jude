package me.rerere.rikkahub.data.voice

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.ChatVoiceReplySegment
import me.rerere.ai.ui.ChatVoiceReplySegmentType
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.model.CachedAudioSource

const val CHAT_VOICE_REPLY_TOOL_NAME = "text_to_speech"

const val CHAT_VOICE_REPLY_TOOL_RESULT_PROMPT =
    "Voice segments accepted for client-side synthesis. Audio generation and delivery are not confirmed. Do not repeat the segments or claim they were sent."

data class ParsedChatVoiceReply(
    val segments: List<ChatVoiceReplySegment>,
    val transcriptStripped: Boolean = false,
) {
    val plainText: String = segments.joinToString("\n\n") { it.displayText() }
}

private fun ChatVoiceReplySegment.displayText(): String =
    if (type == ChatVoiceReplySegmentType.VOICE) {
        text.withoutVoicePaceMarkers().withoutFlexibleVoiceCallAudioTags().trim()
    } else {
        text.withoutLeakedVoicePace()
    }

internal fun ChatVoiceReplySegment.cachedVoiceSources(): List<CachedAudioSource> {
    if (type != ChatVoiceReplySegmentType.VOICE || audioSegments.isEmpty()) return emptyList()
    val speed = text.resolveVoicePlaybackSpeed(pace = pace)
    return audioSegments.map { audio ->
        CachedAudioSource(
            audioUri = audio.audioUri,
            format = AudioFormat.valueOf(audio.format),
            sampleRate = audio.sampleRate,
            playbackSpeed = speed,
        )
    }
}

internal fun parseChatVoiceReplyArguments(
    arguments: JsonElement,
    onTranscript: ((String) -> Unit)? = null,
): ParsedChatVoiceReply? {
    val items = ((arguments as? JsonObject)?.get("segments") as? JsonArray) ?: return null
    if (items.isEmpty()) return null
    val texts = items.map { item ->
        val value = (item as? JsonObject)?.get("text") as? JsonPrimitive ?: return null
        if (!value.isString || value.content.isBlank()) return null
        value.content
    }
    // A model may divide one transcript across narration and speech. Offsets refer to the original parts.
    val scan = findVoiceTranscriptRemovalRanges(texts.joinToString(""))
    var offset = 0
    val segments = items.mapIndexedNotNull { index, item ->
        val values = item as JsonObject
        val typeValue = values["type"] as? JsonPrimitive ?: return null
        if (!typeValue.isString) return null
        val type = when (typeValue.contentOrNull) {
            "text" -> ChatVoiceReplySegmentType.TEXT
            "voice" -> ChatVoiceReplySegmentType.VOICE
            else -> return null
        }
        val text = scan.visiblePart(texts[index], offset).trim()
        offset += texts[index].length
        if (text.isBlank()) return@mapIndexedNotNull null
        if (type == ChatVoiceReplySegmentType.TEXT) {
            val visible = text.withoutLeakedVoicePace()
            if (visible.isBlank()) return@mapIndexedNotNull null
            return@mapIndexedNotNull ChatVoiceReplySegment(type, visible)
        }
        // Synthesis rewrites the transcript, so capture legacy inline controls before stripping them.
        val pace = (values["pace"] as? JsonPrimitive)?.contentOrNull?.toVoicePaceOrNull()
            ?: VOICE_PACE_MARKER_REGEX.find(text)?.groupValues?.get(1)?.toVoicePaceOrNull()
        val spoken = text.withoutVoicePaceMarkers()
        if (spoken.isBlank()) return null
        val translation = (values["translation"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.let(::stripVoiceTranscriptTagForDisplay)?.trim()?.takeIf { it.isNotEmpty() }
        ChatVoiceReplySegment(type, spoken, translation = translation, pace = pace, hasInlineTranslation = translation != null)
    }
    scan.transcript?.let { onTranscript?.invoke(it) }
    return segments.takeIf { list -> list.any { it.type == ChatVoiceReplySegmentType.VOICE } }
        ?.let { ParsedChatVoiceReply(it, transcriptStripped = scan.ranges.isNotEmpty()) }
}

fun UIMessage.chatVoiceReply(): UIMessageAnnotation.ChatVoiceReply? =
    annotations.filterIsInstance<UIMessageAnnotation.ChatVoiceReply>().firstOrNull()

internal fun UIMessage.chatVoiceReplyVoiceSegments(): List<Pair<Int, ChatVoiceReplySegment>> =
    chatVoiceReply()?.segments.orEmpty().mapIndexedNotNull { index, segment ->
        index.takeIf { segment.type == ChatVoiceReplySegmentType.VOICE }?.let { it to segment }
    }

fun UIMessage.chatVoiceReplyDraft(): ParsedChatVoiceReply? = chatVoiceReplyDraft(null)

internal fun UIMessage.chatVoiceReplyDraft(onTranscript: ((String) -> Unit)?): ParsedChatVoiceReply? {
    if (chatVoiceReply() != null) return null
    val replies = parts.filterIsInstance<UIMessagePart.Tool>()
        .filter { it.toolName == CHAT_VOICE_REPLY_TOOL_NAME }
        .mapNotNull { parseChatVoiceReplyArguments(it.inputAsJson(), onTranscript) }
    if (replies.isEmpty()) return null
    return ParsedChatVoiceReply(replies.flatMap { it.segments }, replies.any { it.transcriptStripped })
}

fun UIMessage.hasChatVoiceReplyTool(): Boolean = parts.any { part ->
    part is UIMessagePart.Tool && part.toolName == CHAT_VOICE_REPLY_TOOL_NAME
}

fun UIMessage.hasChatVoiceReplyToolError(): Boolean = parts
    .filterIsInstance<UIMessagePart.Tool>()
    .any { it.toolName == CHAT_VOICE_REPLY_TOOL_NAME && it.chatVoiceReplyError() != null }

fun UIMessage.hasPendingChatVoiceReply(): Boolean {
    if (chatVoiceReply() != null) return false
    if (hasChatVoiceReplyToolError()) return false
    val hasExecutedVoiceTool = parts.any { part ->
        part is UIMessagePart.Tool &&
            part.toolName == CHAT_VOICE_REPLY_TOOL_NAME &&
            part.isExecuted
    }
    if (!hasExecutedVoiceTool) return false
    return chatVoiceReplyDraft() != null
}

fun UIMessage.withChatVoiceReply(reply: ParsedChatVoiceReply): UIMessage {
    val completeReply = reply.withExistingText(this)
    return replaceChatVoiceReplyText(completeReply.plainText).copy(
        annotations = annotations
            .filterNot { it is UIMessageAnnotation.ChatVoiceReply }
            .plus(UIMessageAnnotation.ChatVoiceReply(completeReply.segments)),
    )
}

fun UIMessage.withChatVoiceReplyPlainText(reply: ParsedChatVoiceReply): UIMessage {
    val completeReply = reply.withExistingText(this)
    return replaceChatVoiceReplyText(completeReply.plainText).copy(
        annotations = annotations.filterNot { it is UIMessageAnnotation.ChatVoiceReply },
    )
}

private fun ParsedChatVoiceReply.withExistingText(message: UIMessage): ParsedChatVoiceReply {
    if (message.chatVoiceReply() != null) return this
    val existingText = message.parts
        .filterIsInstance<UIMessagePart.Text>()
        .map { it.text.withoutLeakedVoicePace() }
        .filter { it.isNotBlank() }
        .joinToString("\n\n")
    if (existingText.isBlank()) return this
    if (duplicatesExistingText(existingText)) return this
    return copy(segments = listOf(ChatVoiceReplySegment(ChatVoiceReplySegmentType.TEXT, existingText)) + segments)
}

private fun ParsedChatVoiceReply.duplicatesExistingText(existingText: String): Boolean {
    val normalizedExisting = existingText.normalizeForVoiceDeduplication()
    if (normalizedExisting.isEmpty()) return false
    val normalizedPlain = plainText.normalizeForVoiceDeduplication()
    val normalizedVoiceOnly = segments
        .filter { it.type == ChatVoiceReplySegmentType.VOICE }
        .joinToString("") { it.text }
        .normalizeForVoiceDeduplication()
    return normalizedExisting == normalizedPlain || normalizedExisting == normalizedVoiceOnly
}

private fun String.normalizeForVoiceDeduplication(): String =
    withoutFlexibleVoiceCallAudioTags()
        .replace(Regex("[\\p{P}\\p{S}\\s]+"), "")

private fun UIMessage.replaceChatVoiceReplyText(text: String): UIMessage {
    var textReplaced = false
    val updatedParts = parts.mapNotNull { part ->
        if (part !is UIMessagePart.Text) return@mapNotNull part
        if (textReplaced) return@mapNotNull null
        textReplaced = true
        part.copy(text = text)
    }.let { current ->
        if (textReplaced) current else current + UIMessagePart.Text(text)
    }
    return copy(parts = updatedParts)
}

fun UIMessage.withChatVoiceReplyToolError(error: ChatVoiceReplyError): UIMessage = copy(
    parts = parts.map { part ->
        if (part is UIMessagePart.Tool && part.toolName == CHAT_VOICE_REPLY_TOOL_NAME) {
            part.copy(output = listOf(UIMessagePart.Text(encodeChatVoiceReplyError(error))))
        } else {
            part
        }
    }
)

fun UIMessage.updateChatVoiceReplySegment(
    segmentIndex: Int,
    transform: (ChatVoiceReplySegment) -> ChatVoiceReplySegment,
): UIMessage = copy(
    annotations = annotations.map { annotation ->
        if (annotation is UIMessageAnnotation.ChatVoiceReply) {
            annotation.copy(
                segments = annotation.segments.mapIndexed { index, segment ->
                    if (index == segmentIndex) transform(segment) else segment
                }
            )
        } else {
            annotation
        }
    }
)

fun UIMessage.expandChatVoiceReplySegment(
    segmentIndex: Int,
    replacements: List<ChatVoiceReplySegment>,
): UIMessage = copy(
    annotations = annotations.map { annotation ->
        if (annotation is UIMessageAnnotation.ChatVoiceReply) {
            annotation.copy(
                segments = annotation.segments.flatMapIndexed { index, segment ->
                    if (index == segmentIndex) replacements else listOf(segment)
                }
            )
        } else {
            annotation
        }
    }
)
