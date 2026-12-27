package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.VoiceCallAudioSegment
import me.rerere.rikkahub.data.ai.VoiceCallAudioInputException
import me.rerere.rikkahub.data.ai.chatErrorExplanation
import me.rerere.rikkahub.data.voice.AudioTranscriptCache
import me.rerere.rikkahub.data.voice.AudioTranscriptState
import me.rerere.rikkahub.data.voice.formatVoiceTranscriptForDisplay
import me.rerere.rikkahub.data.voice.voiceCallDisplayTextOrPlainText
import me.rerere.rikkahub.data.voice.withoutVoiceCallPaceMarkers
import me.rerere.rikkahub.data.voice.withoutVoiceCallRealtimeEmotionMarker
import me.rerere.rikkahub.service.ChatError
import kotlin.uuid.Uuid

internal const val VOICE_CALL_REPLY_TRANSLATION_KEY = "voice-call-reply"

internal sealed interface VoiceCallDisplayItem {
    data class Text(
        val text: String,
        val listeningSense: String? = null,
        val sourceLabel: String? = null,
    ) : VoiceCallDisplayItem
    data class Image(val uri: String) : VoiceCallDisplayItem
    data class Voice(
        val text: String,
        val durationSeconds: Int,
        val audioSegment: VoiceCallAudioSegment? = null,
        val isWholeReplyAudio: Boolean = false,
    ) : VoiceCallDisplayItem

    data object Loading : VoiceCallDisplayItem
}

// vm.errors 包含所有会话的历史错误。按 ID 去重，收起提示不影响聊天页的错误记录。
internal class VoiceCallErrorTracker(
    private val conversationId: Uuid,
    private val startedAt: Long,
    initialErrors: List<ChatError>,
) {
    private val seen = initialErrors.mapTo(mutableSetOf()) { it.id }

    fun newErrors(errors: List<ChatError>): List<ChatError> = errors.filter {
        it.conversationId == conversationId && it.timestamp >= startedAt && seen.add(it.id)
    }
}

internal fun Throwable.voiceCallErrorExplanation(): String =
    if (this is VoiceCallAudioInputException) message.orEmpty() else chatErrorExplanation()

private fun AudioTranscriptState.toVoiceCallBubble(): VoiceCallDisplayItem.Text = when (this) {
    is AudioTranscriptState.Ready -> {
        val formatted = formatVoiceTranscriptForDisplay(text)
        VoiceCallDisplayItem.Text(
            text = formatted.spokenText,
            listeningSense = formatted.listeningSense,
            sourceLabel = when {
                source == "inline_model" || source.startsWith("model:") -> "AI 原声听感"
                source.startsWith("asr:") -> "ASR 识别"
                else -> null
            },
        )
    }
    AudioTranscriptState.WaitingForAi -> VoiceCallDisplayItem.Text("等待 AI 听感…")
    AudioTranscriptState.Pending -> VoiceCallDisplayItem.Text("转写中…")
    is AudioTranscriptState.Failed, AudioTranscriptState.Idle -> VoiceCallDisplayItem.Text("语音消息")
}

internal fun lastVoiceCallBubbleTailIndex(items: List<VoiceCallDisplayItem>): Int =
    items.indexOfLast { it !is VoiceCallDisplayItem.Image }

internal val VoiceCallDisplayItem.translationText: String?
    get() = when (this) {
        is VoiceCallDisplayItem.Text -> text
        is VoiceCallDisplayItem.Image -> null
        is VoiceCallDisplayItem.Voice -> text
        VoiceCallDisplayItem.Loading -> null
    }

internal fun VoiceCallDisplayItem.translationKey(index: Int): String? {
    if (translationText == null) return null
    return "voice-call-bubble:$index"
}

internal fun UIMessage.voiceCallTranslationForDisplay(
    index: Int,
    itemCount: Int,
    loadingText: String,
): String? {
    val fullReplyTranslation = voiceCallTranslations[VOICE_CALL_REPLY_TRANSLATION_KEY]
        ?: return voiceCallTranslations["voice-call-bubble:$index"]
            ?: translation.takeIf { itemCount == 1 }
    if (fullReplyTranslation == loadingText) return fullReplyTranslation.takeIf { index == 0 }

    val translatedSegments = fullReplyTranslation.voiceCallDisplaySegments().map { it.text }
    if (translatedSegments.isEmpty() || itemCount <= 0) return null
    fun boundary(position: Int) =
        (position * translatedSegments.size + itemCount - 1) / itemCount
    val start = boundary(index)
    val end = boundary(index + 1)
    return translatedSegments.subList(start, end).joinToString("\n").takeIf { it.isNotBlank() }
}

internal fun UIMessage.voiceCallDisplayItems(
    audioSegmentsOverride: List<VoiceCallAudioSegment> = emptyList(),
    currentAssistantId: String?,
    textGenerationPending: Boolean,
    showAudioTags: Boolean = false,
    transcriptState: (String) -> AudioTranscriptState = AudioTranscriptCache::getState,
): List<VoiceCallDisplayItem> {
    val audioSegments = audioSegmentsOverride.ifEmpty {
        annotations.filterIsInstance<UIMessageAnnotation.VoiceCallRecord>()
            .flatMap { it.audioSegments }
    }
    val fullText = when (role) {
        MessageRole.ASSISTANT -> voiceCallDisplayTextOrPlainText().withoutVoiceCallRealtimeEmotionMarker()
            .withoutVoiceCallPaceMarkers()
        else -> toText()
    }
    val isCurrentAssistant = role == MessageRole.ASSISTANT && id.toString() == currentAssistantId
    if (isCurrentAssistant && textGenerationPending) {
        // Generated text owns bubble visibility; missing alignment or stalled audio must not hide sentences.
        val items = fullText
            .splitVoiceCallDisplayItems(asVoice = true, audioSegments = audioSegments)
            .toMutableList()
        items += VoiceCallDisplayItem.Loading
        return items
    }

    if (role != MessageRole.ASSISTANT || !isCurrentAssistant) {
        val textItems = when (role) {
            MessageRole.ASSISTANT ->
                fullText.splitVoiceCallDisplayItems(asVoice = true, audioSegments = audioSegments)

            else -> {
                val textItems = listOfNotNull(fullText.takeIf { it.isNotBlank() }?.let(VoiceCallDisplayItem::Text))
                if (textItems.isNotEmpty()) textItems else {
                    parts.filterIsInstance<UIMessagePart.Audio>().map { audio ->
                        transcriptState(audio.url).toVoiceCallBubble()
                    }
                }
            }
        }
        val archiveImages = annotations
            .filterIsInstance<UIMessageAnnotation.VoiceCallImageAttachment>()
            .map { VoiceCallDisplayItem.Image(it.uri) }
        return textItems + archiveImages
    }
    return fullText.splitVoiceCallDisplayItems(asVoice = true, audioSegments = audioSegments)
}

private fun String.splitVoiceCallDisplayItems(
    asVoice: Boolean,
    audioSegments: List<VoiceCallAudioSegment> = emptyList(),
): List<VoiceCallDisplayItem> {
    val displaySegments = voiceCallDisplaySegments()
    val hasWholeReplyAudio = audioSegments.size == 1 && displaySegments.size > 1 &&
        audioSegments.single().startPositionMs == null
    val usedAudioSegmentIndexes = mutableSetOf<Int>()

    // Call-only tag metadata is removed after hang-up, but cached audio keeps
    // the exact TTS text. Match without the tag before positional fallback.
    // A timestamp-free legacy recording stays attached once to the first
    // sentence bubble; it must never collapse the reply into one bubble.
    return displaySegments.mapIndexed { displayIndex, segment ->
        val audioSegmentIndex = if (hasWholeReplyAudio) {
            // Keep live bubbles stable when capture finishes; attach whole-reply replay only once.
            0.takeIf { displayIndex == 0 }
        } else if (audioSegments.size == 1) {
            0.takeIf { audioSegments.single().text.matchesVoiceCallDisplayText(segment.text) }
        } else {
            audioSegments.indices.firstOrNull { audioIndex ->
                audioIndex !in usedAudioSegmentIndexes &&
                    audioSegments[audioIndex].text.matchesVoiceCallDisplayText(segment.text)
            } ?: when {
            audioSegments.size == displaySegments.size && displayIndex !in usedAudioSegmentIndexes -> displayIndex
            else -> null
            }
        }
        val audioSegment = audioSegmentIndex?.let { index ->
            if (audioSegments.size != 1) {
                usedAudioSegmentIndexes += index
            }
            audioSegments[index]
        }
        segment.text.toVoiceCallDisplayItem(asVoice, audioSegment, hasWholeReplyAudio && audioSegment != null)
    }
}

private val voiceCallAudioAnnotationPrefixRegex =
    Regex("""^\s*(?:\[[^\]\r\n]{1,80}]|\([^\)\r\n]{1,80}\))\s*""")

private fun String.matchesVoiceCallDisplayText(displayText: String): Boolean {
    return this == displayText ||
        withoutVoiceCallPaceMarkers().replace(voiceCallAudioAnnotationPrefixRegex, "").trim() ==
        displayText.replace(voiceCallAudioAnnotationPrefixRegex, "").trim()
}

private fun String.toVoiceCallDisplayItem(
    asVoice: Boolean,
    audioSegment: VoiceCallAudioSegment? = null,
    isWholeReplyAudio: Boolean = false,
): VoiceCallDisplayItem {
    return if (asVoice) {
        VoiceCallDisplayItem.Voice(
            text = this,
            durationSeconds = audioSegment?.let { audio ->
                val start = audio.startPositionMs
                val end = audio.endPositionMs
                if (start != null && end != null && end > start) ((end - start + 999) / 1_000).toInt() else null
            } ?: estimateVoiceCallDurationSeconds(if (isWholeReplyAudio) audioSegment?.text ?: this else this),
            audioSegment = audioSegment,
            isWholeReplyAudio = isWholeReplyAudio,
        )
    } else {
        VoiceCallDisplayItem.Text(this)
    }
}
