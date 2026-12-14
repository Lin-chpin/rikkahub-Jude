package me.rerere.ai.util

import android.util.Log
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.TokenUsage
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Callback marks stay in Logcat; each completed request writes one bounded timing summary. */
class GenerationTimingTrace(
    private val scope: String,
    private val emit: (String) -> Unit = { Log.i("GenerationTiming", it) },
    private val startedAt: Long = System.nanoTime(),
    private val recordSummary: (Map<DiagnosticField, DiagnosticValue>) -> Unit = { fields ->
        DiagnosticLogStore.record(DiagnosticEventKind.GENERATION_STAGE, fields)
    },
    private val request: GenerationRequestCorrelation? = null,
    val response: GenerationResponseDiagnostics? = null,
) {
    private val traceId = startedAt.toString(16)
    private val recordedStages = ConcurrentHashMap.newKeySet<String>()
    private val firstTextAtMillis = AtomicLong(NO_FIRST_TEXT_MILLIS)
    private val finished = AtomicBoolean(false)
    @Volatile private var composition: RequestComposition? = null
    private var reportedInputTokens: Int? = null
    private var reportedCachedTokens: Int? = null

    fun requestPrepared(body: JsonObject) {
        composition = body.requestComposition()
    }

    fun tokenUsage(usage: TokenUsage) {
        if (usage.promptTokensReported && usage.promptTokens >= 0) reportedInputTokens = usage.promptTokens
        if (usage.cachedTokensReported && usage.cachedTokens >= 0) reportedCachedTokens = usage.cachedTokens
    }

    fun firstText(stage: String, message: UIMessage?) {
        if (stage in recordedStages) return
        firstText(stage, message?.id?.toString(), message?.textCharacterCount() ?: 0)
    }

    fun firstText(stage: String, messageId: String?, characters: Int) {
        if (characters > 0) {
            val elapsedMillis = (System.nanoTime() - startedAt).coerceAtLeast(0L) / 1_000_000
            firstTextAtMillis.compareAndSet(NO_FIRST_TEXT_MILLIS, elapsedMillis)
            markOnce(stage, messageId, characters)
        }
    }

    fun markOnce(stage: String, messageId: String? = null, characters: Int? = null) {
        if (recordedStages.add(stage)) mark(stage, messageId, characters)
    }

    fun mark(stage: String, messageId: String? = null, characters: Int? = null, atNanos: Long = System.nanoTime()) {
        val elapsedMillis = (atNanos - startedAt) / 1_000_000
        emit(
            "trace=$traceId scope=$scope +${elapsedMillis}ms stage=$stage " +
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
        recordSummary(
            buildMap {
                put(DiagnosticField.STAGE, DiagnosticValue.EnumValue("generation_summary"))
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
                }
                composition?.let { bytes ->
                    put(DiagnosticField.SYSTEM_PROMPT_BYTES, DiagnosticValue.NumberValue(bytes.systemBytes))
                    put(DiagnosticField.HISTORY_TEXT_BYTES, DiagnosticValue.NumberValue(bytes.historyTextBytes))
                    put(DiagnosticField.IMAGE_BYTES, DiagnosticValue.NumberValue(bytes.imageBytes))
                    put(DiagnosticField.TOOL_DEFINITION_BYTES, DiagnosticValue.NumberValue(bytes.toolDefinitionBytes))
                    put(DiagnosticField.TOOL_RESULT_BYTES, DiagnosticValue.NumberValue(bytes.toolResultBytes))
                }
                firstTextAtMillis.get().takeIf { it >= 0 }?.let {
                    put(DiagnosticField.FIRST_TOKEN_MS, DiagnosticValue.NumberValue(it))
                }
            },
        )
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
