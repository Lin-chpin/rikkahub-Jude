package me.rerere.rikkahub.ui.pages.chat

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.VoiceCallAudioSegment
import me.rerere.ai.util.GenerationTimingTrace
import me.rerere.rikkahub.data.voice.VoiceCallSpeechInput
import me.rerere.rikkahub.data.voice.VOICE_PACE_MARKER_REGEX
import me.rerere.rikkahub.data.voice.resolveVoicePlaybackSpeed
import me.rerere.rikkahub.data.voice.withoutVoicePaceMarkers
import me.rerere.rikkahub.data.voice.withoutVoiceCallRealtimeEmotionMarker
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.service.sanitizeVoiceCallTextForSpeech
import me.rerere.rikkahub.ui.hooks.CustomTtsState
import me.rerere.rikkahub.utils.ttsQuotedRanges
import me.rerere.tts.model.PlaybackStatus

/**
 * Owns live-call speech playback progress and persisted audio segments.
 *
 * The call screen consumes this state but does not manage synthesis queues or
 * playback timing. Changing TTS behavior should stay in this file so keyboard,
 * dialog, and hang-up lifecycles remain isolated from speech-provider changes.
 */
@Stable
internal class VoiceCallSpeechPlaybackState(initialReplyPending: Boolean) {
    var replyPending by mutableStateOf(initialReplyPending)
        private set
    var replyGeneration by mutableStateOf(0L)
        private set
    var visibleTextLength by mutableStateOf(0)
        private set

    private var spokenMessageId by mutableStateOf<String?>(null)
    private var queuedTextLength by mutableStateOf(0)
    private var queuedSpeechText = ""
    private var queuedIncludesUnfinishedTail by mutableStateOf(false)
    private val queuedSpeechSegments = mutableStateListOf<VoiceCallSpeechSegment>()
    private val interruptedVisibleTextLengths = mutableStateMapOf<String, Int>()
    private val audioSegmentsByMessageId = mutableStateMapOf<String, List<VoiceCallAudioSegment>>()

    private val pendingAudioSaves = mutableSetOf<CompletableDeferred<Unit>>()

    fun trackAudioSave(completion: CompletableDeferred<Unit>) {
        pendingAudioSaves += completion
        completion.invokeOnCompletion { pendingAudioSaves.remove(completion) }
    }

    // stop() cancels the playback worker even if it is already writing a finished clip.
    suspend fun saveReceivedAudio(save: suspend () -> Unit) {
        val saved = CompletableDeferred<Unit>()
        trackAudioSave(saved)
        try {
            withContext(NonCancellable) { save() }
        } finally {
            saved.complete(Unit)
        }
    }

    suspend fun awaitAudioSaves() {
        withTimeoutOrNull(16_000) {
            pendingAudioSaves.toList().forEach { it.await() }
        }
    }

    var excludedSpeechJob: Job? = null
        private set

    fun beginReply(previousSpeechJob: Job? = null) {
        excludedSpeechJob = previousSpeechJob
        replyGeneration++
        replyPending = true
        resetProgress(null)
    }

    fun stopReply() {
        replyGeneration++
        replyPending = false
    }

    fun interruptReply(messageId: String?) {
        replyGeneration++
        messageId?.let { interruptedVisibleTextLengths[it] = visibleTextLength }
        replyPending = false
        resetProgress(null)
    }

    fun isReplyActive(
        loadingJob: Job?,
        playbackStatus: PlaybackStatus,
        currentAssistantId: String?,
        currentAssistantTextLength: Int,
    ): Boolean {
        val playbackActive = playbackStatus == PlaybackStatus.Playing ||
            playbackStatus == PlaybackStatus.Buffering ||
            playbackStatus == PlaybackStatus.Paused
        return loadingJob != null ||
            playbackActive ||
            (replyPending && currentAssistantId != null && visibleTextLength < currentAssistantTextLength)
    }

    fun visibleTextOverride(messageId: String): Int? = interruptedVisibleTextLengths[messageId]

    fun audioSegments(messageId: String): List<VoiceCallAudioSegment> =
        audioSegmentsByMessageId[messageId].orEmpty()

    fun audioSegmentsSnapshot(): Map<String, List<VoiceCallAudioSegment>> =
        audioSegmentsByMessageId.toMap()

    fun audioSegmentCount(): Int = audioSegmentsByMessageId.values.sumOf { it.size }

    fun synchronizeMessage(messageId: String?) {
        if (replyPending && messageId != null && spokenMessageId != messageId) {
            resetProgress(messageId)
        }
    }

    fun queueReply(
        displayText: String,
        speechText: String,
        includeUnfinishedTail: Boolean,
        ttsOnlyReadQuoted: Boolean,
    ) {
        val displaySegments = displayText.voiceCallDisplaySegments(includeUnfinishedTail)
        if (displaySegments.isEmpty()) return
        val effectiveSpeechText = speechText.ifBlank {
            displayText.takeIf { includeUnfinishedTail }.orEmpty()
        }
        if (queuedTextLength == displayText.length &&
            queuedSpeechText == effectiveSpeechText &&
            queuedIncludesUnfinishedTail == includeUnfinishedTail &&
            queuedSpeechSegments.isNotEmpty()
        ) return

        val speechSegments = effectiveSpeechText
            .sanitizeVoiceCallTextForSpeech(
                ttsOnlyReadQuoted = ttsOnlyReadQuoted,
                allowUnquotedFallback = includeUnfinishedTail,
            )
            .voiceCallPlaybackSegments(effectiveSpeechText, includeUnfinishedTail, ttsOnlyReadQuoted)
        queuedTextLength = displayText.length
        queuedSpeechText = effectiveSpeechText
        queuedIncludesUnfinishedTail = includeUnfinishedTail
        queuedSpeechSegments.clear()
        queuedSpeechSegments += displaySegments.mapIndexed { index, displaySegment ->
            VoiceCallSpeechSegment(
                text = speechSegments.getOrNull(index)?.text.orEmpty(),
                endLength = displaySegment.endLength,
                playbackSpeed = speechSegments.getOrNull(index)?.playbackSpeed,
            )
        }
    }

    fun activeMessageId(): String? = spokenMessageId

    fun queuedSegment(index: Int): VoiceCallSpeechSegment? = queuedSpeechSegments.getOrNull(index)

    fun canFinishReply(inputFinished: Boolean, latestAssistantText: String): Boolean {
        return inputFinished &&
            latestAssistantText.isNotBlank() &&
            queuedTextLength >= latestAssistantText.length &&
            visibleTextLength >= latestAssistantText.length
    }

    fun revealThrough(endLength: Int) {
        visibleTextLength = maxOf(visibleTextLength, endLength)
    }

    fun completeReply() {
        replyPending = false
    }

    fun appendAudioSegment(messageId: String, segment: VoiceCallAudioSegment) {
        audioSegmentsByMessageId[messageId] = audioSegmentsByMessageId[messageId].orEmpty() + segment
    }

    private fun resetProgress(messageId: String?) {
        spokenMessageId = messageId
        queuedTextLength = 0
        queuedSpeechText = ""
        queuedIncludesUnfinishedTail = false
        visibleTextLength = 0
        queuedSpeechSegments.clear()
    }
}

@Composable
internal fun rememberVoiceCallSpeechPlaybackState(
    initialReplyPending: Boolean,
): VoiceCallSpeechPlaybackState = remember {
    VoiceCallSpeechPlaybackState(initialReplyPending)
}

@Composable
internal fun BindVoiceCallSpeechPlayback(
    state: VoiceCallSpeechPlaybackState,
    awaitInitialAssistantReply: Boolean,
    speechInput: StateFlow<VoiceCallSpeechInput>,
    loadingJob: Job?,
    useWholeReplyTts: Boolean,
    ttsOnlyReadQuoted: Boolean,
    tts: CustomTtsState,
    filesManager: FilesManager,
    recordFlow: (String) -> Unit,
) {
    val latestLoadingJob by rememberUpdatedState(loadingJob)

    LaunchedEffect(awaitInitialAssistantReply) {
        if (awaitInitialAssistantReply && !state.replyPending) state.beginReply()
    }

    LaunchedEffect(state.replyPending, state.replyGeneration, useWholeReplyTts) {
        if (!state.replyPending) return@LaunchedEffect
        val sourceDeadline = SystemClock.elapsedRealtime() + 30_000
        var generationJob: Job? = null
        var lastGenerationGate: String? = null
        var loggedMessageId: String? = null
        val timing = GenerationTimingTrace("voice_call_speech_queue")
        while (state.replyPending) {
            val input = speechInput.value
            if (generationJob == null) {
                val gate = when {
                    input.generationJob == null -> "source_missing"
                    input.generationJob.isCancelled || input.cancelled -> "source_cancelled"
                    input.generationJob === state.excludedSpeechJob -> "previous_source"
                    latestLoadingJob != null && input.generationJob !== latestLoadingJob -> "job_mismatch"
                    else -> null
                }
                if (gate != null) {
                    if (SystemClock.elapsedRealtime() >= sourceDeadline) {
                        recordFlow("TTS等待生成源超时")
                        state.completeReply()
                        return@LaunchedEffect
                    }
                    if (lastGenerationGate != gate) {
                        recordFlow(
                            "TTS等待生成源 gate=$gate " +
                                "loadingJobActive=${latestLoadingJob?.isActive == true} " +
                                "inputFinished=${input.finished} cancelled=${input.cancelled}"
                        )
                        lastGenerationGate = gate
                    }
                    delay(20)
                    continue
                }
                if (input.generationJob == null) continue
                generationJob = input.generationJob
                lastGenerationGate = null
                recordFlow("TTS已绑定生成源 inputFinished=${input.finished}")
            }
            if (input.generationJob !== generationJob || input.cancelled || generationJob?.isCancelled == true) {
                recordFlow(
                    "TTS生成源中断 sameJob=${input.generationJob === generationJob} " +
                        "cancelled=${input.cancelled}"
                )
                break
            }
            if (input.finished && input.displayText().isBlank()) {
                recordFlow("TTS输入结束但无显示文本")
                state.completeReply()
                break
            }
            val reply = input.message
            if (reply != null && (!useWholeReplyTts || input.finished)) {
                val displayText = input.displayText()
                val speechText = input.speechText()
                state.synchronizeMessage(reply.id.toString())
                state.queueReply(
                    displayText = displayText,
                    speechText = speechText,
                    includeUnfinishedTail = input.finished,
                    ttsOnlyReadQuoted = ttsOnlyReadQuoted,
                )
                timing.firstText("speech_queue_ready", reply.id.toString(), speechText.length)
                if (loggedMessageId != reply.id.toString()) {
                    loggedMessageId = reply.id.toString()
                    recordFlow(
                        "TTS收到助手消息 messageId=${reply.id} displayChars=${displayText.length} " +
                            "speechChars=${speechText.length} inputFinished=${input.finished} " +
                            "mode=${if (useWholeReplyTts) "whole_reply" else "sentence"}"
                    )
                }
                if (input.finished) {
                    break
                }
            }
            delay(20)
        }
    }

    LaunchedEffect(state.activeMessageId(), state.replyGeneration) {
        val messageId = state.activeMessageId() ?: return@LaunchedEffect
        val speechQueue = VoiceCallSpeechQueue()
        var nextSpeechIndex = 0
        while (state.activeMessageId() == messageId) {
            val input = speechInput.value
            if (input.cancelled || input.message?.id?.toString() != messageId) break
            val displayText = input.displayText()
            val speechText = input.speechText()
            val segment = state.queuedSegment(nextSpeechIndex)
            if (segment == null) {
                if (state.canFinishReply(input.finished, displayText)) {
                    state.completeReply()
                    break
                }
                delay(60)
                continue
            }

            if (segment.waitsForSpeechProjection(!input.finished)) {
                delay(60)
                continue
            }

            if (segment.text.isBlank()) {
                state.revealThrough(segment.endLength)
                nextSpeechIndex++
                continue
            }

            val ttsText = if (useWholeReplyTts) {
                speechText.sanitizeVoiceCallTextForSpeech(
                    ttsOnlyReadQuoted = ttsOnlyReadQuoted,
                    allowUnquotedFallback = input.finished,
                )
            } else {
                segment.text.sanitizeVoiceCallTextForSpeech()
            }
            if (ttsText.isBlank()) {
                if (input.finished) {
                    recordFlow(
                        "TTS句段为空，跳过 messageId=$messageId segmentIndex=$nextSpeechIndex " +
                            "displayChars=${segment.text.length}"
                    )
                    state.revealThrough(segment.endLength)
                    nextSpeechIndex++
                    continue
                }
                delay(60)
                continue
            }

            val flushCalled = speechQueue.flushForNextSegment()
            val segmentIndex = nextSpeechIndex
            input.timing?.markOnce("tts_input_submitted", messageId, ttsText.length)
            Log.i(
                "VoiceCallSpeechPlayback",
                "tts_timing stage=segment_submitted messageId=$messageId " +
                    "segmentIndex=$segmentIndex mode=${if (useWholeReplyTts) "whole_reply" else "sentence"} " +
                    "chars=${ttsText.length} flush=$flushCalled",
            )
            val wholeReply = if (useWholeReplyTts) {
                ttsText.voiceCallPlaybackSegments(speechText, quotedOnly = ttsOnlyReadQuoted)
            } else emptyList()
            val dynamicSpeed = wholeReply.firstOrNull()?.playbackSpeed
                ?: segment.playbackSpeed ?: segment.text.resolveVoicePlaybackSpeed()
            tts.speak(
                text = ttsText,
                playbackSpeed = dynamicSpeed,
                flushCalled = flushCalled,
                chunked = false,
                emotion = null,
                preferStreaming = true,
                onTiming = input.timing?.let { timing ->
                    { stage -> timing.markOnce(stage.logName, messageId) }
                },
                onAudioReady = { response ->
                    Log.i(
                        "VoiceCallSpeechPlayback",
                        "tts_timing stage=segment_audio_ready messageId=$messageId " +
                            "segmentIndex=$segmentIndex bytes=${response.audioData.size} format=${response.format}",
                    )
                    recordFlow(
                        "收到TTS音频回调 messageId=" + messageId +
                            ", bytes=" + response.audioData.size +
                            ", format=" + response.format +
                            ", sampleRate=" + response.sampleRate
                    )
                    state.saveReceivedAudio {
                        runCatching {
                            val file = filesManager.saveManagedFromBytes(
                                folder = FileFolders.UPLOAD,
                                bytes = response.audioData,
                                displayName = "voice-call-audio",
                                mimeType = "audio/*",
                            )
                            val audioUri = filesManager.getFile(file).toUri().toString()
                            state.appendAudioSegment(
                                messageId = messageId,
                                segment = VoiceCallAudioSegment(
                                    text = ttsText,
                                    audioUri = audioUri,
                                    format = response.format.name,
                                    sampleRate = response.sampleRate,
                                ),
                            )
                            recordFlow(
                                "音频文件保存成功 messageId=" + messageId +
                                    ", bytes=" + response.audioData.size +
                                    ", segmentCount=" + state.audioSegments(messageId).size
                            )
                        }.onFailure { error ->
                            recordFlow(
                                "音频文件保存失败 messageId=" + messageId +
                                    ", error=" + error::class.simpleName
                            )
                        }
                    }
                }
            )
            recordFlow(
                "调用tts.speak messageId=" + messageId +
                    ", textLength=" + ttsText.length +
                    ", mode=" + (if (useWholeReplyTts) "whole_reply" else "sentence") +
                        ", flush=" + flushCalled +
                        ", chunked=false" +
                    ", emotion=none speed=$dynamicSpeed"
            )

            val sessionId = tts.playbackSessionId.value
            val startState = withTimeoutOrNull(20_000) {
                tts.playbackState
                    .filter {
                        it.status == PlaybackStatus.Playing ||
                            it.status == PlaybackStatus.Ended ||
                            it.status == PlaybackStatus.Idle ||
                            it.status == PlaybackStatus.Error
                    }
                    .first()
            }

            // Bubble reveal delays are independent of audio position, especially while buffering.
            val paceJob = if (startState?.status == PlaybackStatus.Playing &&
                wholeReply.any { it.playbackSpeed != dynamicSpeed }
            ) launch {
                var currentSpeed = dynamicSpeed
                while (state.replyPending && state.activeMessageId() == messageId &&
                    tts.playbackSessionId.value == sessionId
                ) {
                    val playback = tts.playbackState.value
                    if (playback.status == PlaybackStatus.Playing) {
                        val speed = wholeReply.voiceCallSpeedAt(playback.positionMs, playback.durationMs)
                        if (speed != currentSpeed) {
                            tts.setSpeed(speed)
                            currentSpeed = speed
                            recordFlow("整段 TTS调速 session=$sessionId positionMs=${playback.positionMs} speed=$speed")
                        }
                    }
                    delay(50)
                }
            } else null
            when (startState?.status) {
                PlaybackStatus.Playing -> {
                    Log.i(
                        "VoiceCallSpeechPlayback",
                        "tts_timing stage=segment_playback_state messageId=$messageId " +
                            "segmentIndex=$segmentIndex status=playing",
                    )
                    recordFlow("TTS开始播放 messageId=$messageId")
                    if (state.activeMessageId() != messageId) return@LaunchedEffect
                    if (useWholeReplyTts) {
                        // 整段合成：单条音频按估算节奏逐句揭示，近似跟随朗读进度。
                        displayText.voiceCallDisplaySegments().forEach { displaySegment ->
                            if (state.activeMessageId() != messageId) return@LaunchedEffect
                            state.revealThrough(displaySegment.endLength)
                            delay(voiceCallRevealDelayMillis(displaySegment.text))
                        }
                    } else {
                        // 逐句合成：只揭示当前正在朗读的句子，保证气泡文本与音频一一对应。
                        state.revealThrough(segment.endLength)
                    }
                }

                PlaybackStatus.Ended,
                PlaybackStatus.Idle,
                PlaybackStatus.Error,
                null -> {
                    Log.i(
                        "VoiceCallSpeechPlayback",
                        "tts_timing stage=segment_playback_state messageId=$messageId " +
                            "segmentIndex=$segmentIndex status=${startState?.status ?: "timeout"}",
                    )
                    recordFlow("TTS未进入播放态 status=" + (startState?.status ?: "timeout"))
                    state.revealThrough(segment.endLength)
                }

                else -> Unit
            }

            if (startState?.status == PlaybackStatus.Playing) {
                withTimeoutOrNull(180_000) {
                    tts.playbackState
                        .filter {
                            it.status == PlaybackStatus.Ended ||
                                it.status == PlaybackStatus.Error ||
                                it.status == PlaybackStatus.Idle
                        }
                        .first()
                }
                recordFlow(
                    "TTS播放等待结束 messageId=" + messageId +
                        ", status=" + tts.playbackState.value.status
                )
                Log.i(
                    "VoiceCallSpeechPlayback",
                    "tts_timing stage=segment_playback_finished messageId=$messageId " +
                        "segmentIndex=$segmentIndex status=${tts.playbackState.value.status}",
                )
                if (state.activeMessageId() != messageId) return@LaunchedEffect
                state.revealThrough(segment.endLength)
            }

            paceJob?.cancel()
            if (useWholeReplyTts) {
                state.revealThrough(displayText.length)
                state.completeReply()
                break
            }
            nextSpeechIndex++
        }
    }
}

internal data class VoiceCallSpeechSegment(
    val text: String,
    val endLength: Int,
    val playbackSpeed: Float? = null,
)

private val trailingVoiceDirections = Regex("""[\[［【(（][^\[［【(（\]］】)）\r\n]{1,32}[\]］】)）]""")

internal fun String.voiceCallPlaybackSegments(
    original: String,
    includeUnfinishedTail: Boolean = true,
    quotedOnly: Boolean = false,
): List<VoiceCallSpeechSegment> {
    val spoken = voiceCallDisplaySegments(includeUnfinishedTail)
    if (spoken.isEmpty()) return emptyList()
    val quotes = if (quotedOnly) original.ttsQuotedRanges() else emptyList()
    var cursor = 0
    val markedText = if (quotes.isEmpty()) original else quotes.joinToString("\n") { range ->
        // Use the actual opening quote. The same words may also occur in narration.
        val before = original.substring(cursor, range.first - 1).trimEnd()
        // Directions may stack, e.g. [pace:fast][sad]“...”. Exclude earlier narration.
        var prefixStart = before.length
        for (direction in trailingVoiceDirections.findAll(before).toList().asReversed()) {
            if (before.substring(direction.range.last + 1, prefixStart).isNotBlank()) break
            prefixStart = direction.range.first
        }
        val prefix = before.substring(prefixStart)
        cursor = range.last + 2
        prefix + original.substring(range)
    }
    val source = markedText.voiceCallDisplaySegments(keepPaceMarkers = true)
    // Quoted-only narration and code removal can drop entire sentences before synthesis.
    // Rebuild from the first spoken sentence so streaming updates never apply the limit twice.
    var previousSpeed: Float? = null
    var next = 0
    return spoken.map { sentence ->
        val index = if (source.size == spoken.size) next else {
            (next until source.size).firstOrNull { i ->
                source[i].text.withoutVoiceCallRealtimeEmotionMarker()
                    .withoutVoicePaceMarkers().contains(sentence.text)
            } ?: next
        }
        next = index + 1
        val marked = source.getOrNull(index)?.text ?: sentence.text
        val target = marked.resolveVoicePlaybackSpeed()
        val speed = previousSpeed?.let { target.coerceIn(it - 0.10f, it + 0.10f) } ?: target
        previousSpeed = speed
        sentence.copy(playbackSpeed = speed)
    }
}

internal fun List<VoiceCallSpeechSegment>.voiceCallSpeedAt(
    positionMs: Long,
    durationMs: Long = 0L,
    alignedLength: Int? = null,
): Float {
    if (isEmpty()) return 1f
    if (alignedLength != null) {
        return (lastOrNull { it.endLength <= alignedLength } ?: first()).playbackSpeed ?: 1f
    }
    // Without timestamps, scale sentence weights to the known media duration when available.
    val total = if (durationMs > 0) sumOf { estimateVoiceCallDurationSeconds(it.text) } else 0
    var elapsed = 0L
    for (sentence in this) {
        elapsed += estimateVoiceCallDurationSeconds(sentence.text)
        val endMs = if (total > 0) durationMs * elapsed / total else elapsed * 1_000
        if (positionMs < endMs) return sentence.playbackSpeed ?: 1f
    }
    return last().playbackSpeed ?: 1f
}

internal fun String.voiceCallDisplaySegments(
    includeUnfinishedTail: Boolean = true,
    keepPaceMarkers: Boolean = false,
): List<VoiceCallSpeechSegment> {
    val result = mutableListOf<VoiceCallSpeechSegment>()
    var start = 0
    var index = 0
    while (index < length) {
        if (keepPaceMarkers && this[index] in "[［【(（") {
            val pace = VOICE_PACE_MARKER_REGEX.matchAt(this, index)
            if (pace != null) {
                index = pace.range.last + 1
                continue
            }
        }
        if (this[index].isVoiceCallSentenceBoundary()) {
            var endExclusive = index + 1
            while (endExclusive < length && this[endExclusive].isVoiceCallSentenceBoundary()) {
                endExclusive++
            }
            val segment = substring(start, endExclusive).trim()
            if (segment.isNotBlank()) {
                result += VoiceCallSpeechSegment(segment, endExclusive)
            }
            start = endExclusive
            while (start < length && this[start].isWhitespace()) start++
            index = start
        } else {
            index++
        }
    }
    if (includeUnfinishedTail) {
        val tail = if (start < length) substring(start).trim() else ""
        if (tail.isNotBlank()) result += VoiceCallSpeechSegment(tail, length)
    }
    return result
}

internal fun estimateVoiceCallDurationSeconds(text: String): Int {
    val chineseChars = text.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
    val otherChars = (text.length - chineseChars).coerceAtLeast(0)
    return ((chineseChars / 4.2f) + (otherChars / 9.0f))
        .toInt()
        .coerceIn(1, 60)
}

private fun Char.isVoiceCallSentenceBoundary(): Boolean =
    this in setOf('。', '！', '？', '.', '!', '?', '…', '\n')

private fun voiceCallRevealDelayMillis(text: String): Long {
    return (estimateVoiceCallDurationSeconds(text) * 300L)
        .coerceIn(450L, 1_200L)
}
