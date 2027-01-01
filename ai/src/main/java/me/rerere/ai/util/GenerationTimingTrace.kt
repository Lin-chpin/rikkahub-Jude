package me.rerere.ai.util

import android.util.Log
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.TokenUsage
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.common.android.Logging
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.StreamOutputTiming
import me.rerere.ai.ui.UIMessagePart
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Callback marks stay in Logcat; each completed request writes one bounded timing summary. */
class GenerationTimingTrace(
    private val scope: String,
    private val emit: (String) -> Unit = { Log.i("GenerationTiming", it) },
    val startedAt: Long = System.nanoTime(),
    private val recordSummary: (Map<DiagnosticField, DiagnosticValue>) -> Unit = { fields ->
        DiagnosticLogStore.record(DiagnosticEventKind.GENERATION_STAGE, fields)
    },
    private val request: GenerationRequestCorrelation? = null,
    val response: GenerationResponseDiagnostics? = null,
    private val elapsedStart: Long? = null,
    private val elapsedClock: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    private val traceId = startedAt.toString(16)
    val stepId = response?.stepId ?: (startedAt and Long.MAX_VALUE)
    private val recordedStages = ConcurrentHashMap.newKeySet<String>()
    private val firstTextAtMillis = AtomicLong(NO_FIRST_TEXT_MILLIS)
    private val firstChunkAtMillis = AtomicLong(NO_FIRST_TEXT_MILLIS)
    private val firstEmittedAtMillis = AtomicLong(NO_FIRST_TEXT_MILLIS)
    private val finished = AtomicBoolean(false)
    @Volatile private var composition: RequestComposition? = null
    private var reportedInputTokens: Int? = null
    private var reportedCachedTokens: Int? = null
    private var reportedOutputTokens: Int? = null
    var outputTiming: StreamOutputTiming? = null
        private set
    private var audioPreparationMs = 0L
    private var audioCounts: AudioCounts? = null

    private data class AudioCounts(val hits: Int, val misses: Int, val direct: Int)

    fun audioPrepared(durationMs: Long, historyHits: Int, historyMisses: Int, directCount: Int) {
        // A rejected call may run preparation twice. Counts describe the final projection.
        audioPreparationMs += durationMs
        audioCounts = AudioCounts(historyHits, historyMisses, directCount)
    }

    fun requestPrepared(body: JsonObject) {
        composition = body.requestComposition()
    }

    fun tokenUsage(usage: TokenUsage) {
        if (usage.promptTokensReported && usage.promptTokens >= 0) reportedInputTokens = usage.promptTokens
        if (usage.cachedTokensReported && usage.cachedTokens >= 0) reportedCachedTokens = usage.cachedTokens
        if (usage.completionTokens > 0) reportedOutputTokens = usage.completionTokens
    }

    fun firstText(stage: String, message: UIMessage?) {
        if (stage == "text_event_emitted" && firstTextAtMillis.get() < 0) return
        if (stage in recordedStages) return
        firstText(stage, message?.id?.toString(), message?.textCharacterCount() ?: 0)
    }

    fun firstText(stage: String, messageId: String?, characters: Int, atNanos: Long = System.nanoTime()) {
        if (characters > 0) {
            val elapsedMillis = (atNanos - startedAt).coerceAtLeast(0L) / 1_000_000
            // A continuation can already contain text from the previous tool step.
            if (stage == "provider_text_consumed") {
                firstTextAtMillis.compareAndSet(NO_FIRST_TEXT_MILLIS, elapsedMillis)
            }
            if (stage == "text_event_emitted" && firstTextAtMillis.get() >= 0) {
                firstEmittedAtMillis.compareAndSet(NO_FIRST_TEXT_MILLIS, elapsedMillis)
            }
            if (recordedStages.add(stage)) mark(stage, messageId, characters, atNanos)
        }
    }

    fun markOnce(stage: String, messageId: String? = null, characters: Int? = null) {
        if (recordedStages.add(stage)) mark(stage, messageId, characters)
    }

    fun mark(stage: String, messageId: String? = null, characters: Int? = null, atNanos: Long = System.nanoTime()) {
        val elapsedMillis = (atNanos - startedAt) / 1_000_000
        if (stage == "provider_first_chunk_consumed") {
            firstChunkAtMillis.compareAndSet(NO_FIRST_TEXT_MILLIS, elapsedMillis.coerceAtLeast(0L))
        }
        val realTime = elapsedStart?.let { "elapsedMs=${elapsedClock() - it} " }.orEmpty()
        emit(
            "trace=$traceId scope=$scope +${elapsedMillis}ms stage=$stage $realTime" +
                "messageId=${messageId ?: "none"} chars=${characters ?: 0}",
        )
    }

    fun finish(
        source: String,
        modelId: String,
        result: String,
        atNanos: Long = System.nanoTime(),
        failure: Throwable? = null,
    ) {
        if (!finished.compareAndSet(false, true)) return
        val durationMillis = ((atNanos - startedAt) / 1_000_000).coerceAtLeast(0L)
        val fields = buildMap {
            put(DiagnosticField.STAGE, DiagnosticValue.EnumValue("generation_summary"))
            put(DiagnosticField.STEP_ID, DiagnosticValue.NumberValue(stepId))
            put(DiagnosticField.SOURCE, DiagnosticValue.EnumValue(source))
            put(DiagnosticField.MODEL_ID, DiagnosticValue.ModelIdValue(modelId))
            put(DiagnosticField.DURATION_MS, DiagnosticValue.NumberValue(durationMillis))
            put(DiagnosticField.RESULT, DiagnosticValue.EnumValue(result))
            response?.let { putAll(it.summary()) }
            failure?.let { put(DiagnosticField.EXCEPTION_TYPES, DiagnosticLogStore.exceptionTypes(it)) }
            request?.let { correlation ->
                correlation.conversationTag?.let {
                    put(DiagnosticField.CONVERSATION_TAG, DiagnosticValue.ConversationTagValue(it))
                }
                put(DiagnosticField.TURN, DiagnosticValue.NumberValue(correlation.turn.toLong()))
                put(
                    DiagnosticField.TOOL_CONTINUATION_INDEX,
                    DiagnosticValue.NumberValue(correlation.toolContinuationIndex.toLong()),
                )
                put(DiagnosticField.INPUT_TOKENS, reportedInputTokens.toDiagnosticTokenCount())
                put(DiagnosticField.CACHED_TOKENS, reportedCachedTokens.toDiagnosticTokenCount())
                put(DiagnosticField.OUTPUT_TOKENS, reportedOutputTokens.toDiagnosticTokenCount())
            }
            audioCounts?.let {
                put(DiagnosticField.AUDIO_PREPARE_MS, DiagnosticValue.NumberValue(audioPreparationMs))
                put(DiagnosticField.AUDIO_HISTORY_HITS, DiagnosticValue.NumberValue(it.hits.toLong()))
                put(DiagnosticField.AUDIO_HISTORY_MISSES, DiagnosticValue.NumberValue(it.misses.toLong()))
                put(DiagnosticField.DIRECT_AUDIO_COUNT, DiagnosticValue.NumberValue(it.direct.toLong()))
            }
            composition?.let { bytes ->
                put(DiagnosticField.SYSTEM_PROMPT_BYTES, DiagnosticValue.NumberValue(bytes.systemBytes))
                put(DiagnosticField.HISTORY_TEXT_BYTES, DiagnosticValue.NumberValue(bytes.historyTextBytes))
                put(DiagnosticField.IMAGE_BYTES, DiagnosticValue.NumberValue(bytes.imageBytes))
                put(DiagnosticField.AUDIO_BYTES, DiagnosticValue.NumberValue(bytes.audioBytes))
                put(DiagnosticField.TOOL_DEFINITION_BYTES, DiagnosticValue.NumberValue(bytes.toolDefinitionBytes))
                put(DiagnosticField.TOOL_RESULT_BYTES, DiagnosticValue.NumberValue(bytes.toolResultBytes))
            }
            firstChunkAtMillis.get().takeIf { it >= 0 }?.let {
                put(DiagnosticField.FIRST_CHUNK_MS, DiagnosticValue.NumberValue(it))
            }
            firstEmittedAtMillis.get().takeIf { it >= 0 }?.let {
                put(DiagnosticField.FIRST_EMITTED_TEXT_MS, DiagnosticValue.NumberValue(it))
            }
            firstTextAtMillis.get().takeIf { it >= 0 }?.let {
                put(DiagnosticField.FIRST_TOKEN_MS, DiagnosticValue.NumberValue(it))
                if (durationMillis >= it) {
                    put(DiagnosticField.AFTER_FIRST_TOKEN_MS, DiagnosticValue.NumberValue(durationMillis - it))
                    if (result == "success" && durationMillis > it) {
                        outputTiming = reportedOutputTokens?.let { tokens ->
                            StreamOutputTiming(tokens, durationMillis - it)
                        }
                    }
                }
            }
        }
        recordSummary(fields)
        if (request != null) runCatching {
            val summary = fields.mapNotNull { (key, value) ->
                (value as? DiagnosticValue.NumberValue)?.let { "${key.name.lowercase()}=${it.value}" }
            }.joinToString(" ")
            Logging.log("GenerationTiming", summary)
            emit(summary)
        }
    }
}

data class GenerationRequestCorrelation(
    val conversationTag: String?,
    val turn: Int,
    val toolContinuationIndex: Int,
)

private fun Int?.toDiagnosticTokenCount(): DiagnosticValue =
    this?.let { DiagnosticValue.NumberValue(it.toLong()) } ?: DiagnosticValue.NotReported

private const val NO_FIRST_TEXT_MILLIS = -1L

fun UIMessage.textCharacterCount(): Int = parts.sumOf { part ->
    if (part is UIMessagePart.Text) part.text.length else 0
}
