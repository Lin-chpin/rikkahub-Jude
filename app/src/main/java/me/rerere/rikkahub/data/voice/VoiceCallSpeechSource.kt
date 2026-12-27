package me.rerere.rikkahub.data.voice

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.GenerationTimingTrace
import kotlin.uuid.Uuid

private val paceBrackets = "[]［］【】()（）\n".toCharArray()
private val paceValuePrefix = Regex("""(?i)^(?:pace|speed)\s*[:：=]""")

// Wait for the rest of a streaming marker before treating its decimal point as punctuation.
private fun String.withoutUnfinishedPaceMarker(): String {
    val open = lastIndexOfAny(paceBrackets)
    if (open < 0 || this[open] !in "[［【(（") return this
    val suffix = substring(open + 1).trim()
    return if ("pace".startsWith(suffix, true) || "speed".startsWith(suffix, true) ||
        paceValuePrefix.containsMatchIn(suffix)
    ) substring(0, open) else this
}

internal fun String.withoutVoiceCallPaceMarkers(): String =
    withoutUnfinishedPaceMarker().withoutVoicePaceMarkers()

/** Transient speech input; generation and tagging finish independently of Room and UI updates. */
internal data class VoiceCallSpeechInput(
    val generationJob: Job? = null,
    val message: UIMessage? = null,
    val finished: Boolean = false,
    val cancelled: Boolean = false,
    val tagMode: VoiceCallAudioTagMode = VoiceCallAudioTagMode.DISABLED,
    val timing: GenerationTimingTrace? = null,
) {
    fun displayText(): String {
        val reply = message ?: return ""
        val text = if (tagMode == VoiceCallAudioTagMode.REALTIME_MODEL) {
            reply.toText()
        } else {
            reply.voiceCallDisplayTextOrPlainText()
        }
        return text.withoutVoiceCallRealtimeEmotionMarker().withoutVoiceCallPaceMarkers()
    }

    fun speechText(): String {
        val reply = message ?: return ""
        return when {
            tagMode == VoiceCallAudioTagMode.REALTIME_MODEL -> reply.toText()
                .withoutIncompleteVoiceCallAudioTag()
                .withoutVoiceCallRealtimeEmotionMarker()
            else -> reply.voiceCallSpeechTextOrPlainText().withoutVoiceCallRealtimeEmotionMarker()
        }.withoutUnfinishedPaceMarker()
    }
}

internal class VoiceCallSpeechSource {
    private val input = MutableStateFlow(VoiceCallSpeechInput())
    val state = input.asStateFlow()

    fun begin(
        generationJob: Job,
        historyMessageIds: Set<Uuid>,
        tagMode: VoiceCallAudioTagMode,
        timing: GenerationTimingTrace? = null,
    ): Reply {
        generationJob.ensureActive()
        input.value = VoiceCallSpeechInput(generationJob = generationJob, tagMode = tagMode, timing = timing)
        return Reply(generationJob, historyMessageIds)
    }

    inner class Reply internal constructor(
        private val generationJob: Job,
        private val historyMessageIds: Set<Uuid>,
    ) {
        fun currentReply(messages: List<UIMessage>): UIMessage? = messages.lastOrNull {
            it.role == MessageRole.ASSISTANT && it.id !in historyMessageIds
        }

        fun publish(messages: List<UIMessage>) {
            currentReply(messages)?.let { reply ->
                input.update { if (generationJob.isActive && it.generationJob === generationJob && !it.finished) it.copy(message = reply) else it }
            }
        }

        fun finish(cancelled: Boolean = false) {
            input.update { if (it.generationJob === generationJob) it.copy(finished = true, cancelled = cancelled) else it }
        }
    }
}
