package me.rerere.ai.util

import android.util.Log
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
) {
    private val traceId = startedAt.toString(16)
    private val recordedStages = ConcurrentHashMap.newKeySet<String>()
    private val firstTextAtMillis = AtomicLong(NO_FIRST_TEXT_MILLIS)
    private val finished = AtomicBoolean(false)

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

    fun finish(source: String, modelId: String, result: String, atNanos: Long = System.nanoTime()) {
        if (!finished.compareAndSet(false, true)) return
        val durationMillis = ((atNanos - startedAt) / 1_000_000).coerceAtLeast(0L)
        recordSummary(
            buildMap {
                put(DiagnosticField.STAGE, DiagnosticValue.EnumValue("generation_summary"))
                put(DiagnosticField.SOURCE, DiagnosticValue.EnumValue(source))
                put(DiagnosticField.MODEL_ID, DiagnosticValue.ModelIdValue(modelId))
                put(DiagnosticField.DURATION_MS, DiagnosticValue.NumberValue(durationMillis))
                put(DiagnosticField.RESULT, DiagnosticValue.EnumValue(result))
                firstTextAtMillis.get().takeIf { it >= 0 }?.let {
                    put(DiagnosticField.FIRST_TOKEN_MS, DiagnosticValue.NumberValue(it))
                }
            },
        )
    }
}

private const val NO_FIRST_TEXT_MILLIS = -1L

fun UIMessage.textCharacterCount(): Int = parts.sumOf { part ->
    if (part is UIMessagePart.Text) part.text.length else 0
}
