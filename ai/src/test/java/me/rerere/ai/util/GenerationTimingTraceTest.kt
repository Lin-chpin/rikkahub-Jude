package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.TokenUsage
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticValue
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationTimingTraceTest {
    @Test
    fun generationSummaryKeepsReportedZeroAndCountsWithoutRetainingContent() {
        val summaries = mutableListOf<Map<DiagnosticField, DiagnosticValue>>()
        val trace = GenerationTimingTrace(
            scope = "test",
            recordSummary = { summaries.add(it) },
            request = GenerationRequestCorrelation("0123456789abcdef01234567", turn = 12, toolContinuationIndex = 1),
        )
        trace.requestPrepared(Json.parseToJsonElement("""{"instructions":"private rules","input":"private text"}""").jsonObject)
        trace.tokenUsage(TokenUsage(promptTokens = 40000, cachedTokens = 0, cachedTokensReported = true))
        trace.tokenUsage(TokenUsage(completionTokens = 150))
        trace.finish("Normal", "model", "success")

        val fields = summaries.single()
        assertEquals(DiagnosticValue.NumberValue(40000), fields[DiagnosticField.INPUT_TOKENS])
        assertEquals(DiagnosticValue.NumberValue(0), fields[DiagnosticField.CACHED_TOKENS])
        assertEquals(DiagnosticValue.NumberValue(15), fields[DiagnosticField.SYSTEM_PROMPT_BYTES])
        assertEquals(DiagnosticValue.NumberValue(14), fields[DiagnosticField.HISTORY_TEXT_BYTES])
        assertEquals(DiagnosticValue.NumberValue(12), fields[DiagnosticField.TURN])
        assertEquals(DiagnosticValue.NumberValue(1), fields[DiagnosticField.TOOL_CONTINUATION_INDEX])
        assertEquals(DiagnosticValue.ConversationTagValue("0123456789abcdef01234567"), fields[DiagnosticField.CONVERSATION_TAG])
    }

    @Test
    fun failedGenerationBeforeSerializationDistinguishesMissingUsageAndComposition() {
        val summaries = mutableListOf<Map<DiagnosticField, DiagnosticValue>>()
        val trace = GenerationTimingTrace(
            scope = "test",
            recordSummary = { summaries.add(it) },
            request = GenerationRequestCorrelation(null, turn = 12, toolContinuationIndex = 0),
        )
        trace.finish("Normal", "model", "failure")

        val fields = summaries.single()
        assertEquals(DiagnosticValue.NotReported, fields[DiagnosticField.INPUT_TOKENS])
        assertEquals(DiagnosticValue.NotReported, fields[DiagnosticField.CACHED_TOKENS])
        assertFalse(DiagnosticField.CONVERSATION_TAG in fields)
        assertFalse(DiagnosticField.SYSTEM_PROMPT_BYTES in fields)
    }

    @Test
    fun earlierAsrEventAndLaterStagesUseTheSameMonotonicOrigin() {
        val logs = mutableListOf<String>()
        val stopAt = System.nanoTime() - 30_000_000L
        val trace = GenerationTimingTrace("voice_call_turn", logs::add, startedAt = stopAt)

        trace.mark("asr_speech_stopped", atNanos = stopAt)
        trace.mark("asr_final", atNanos = stopAt + 20_000_000L)
        repeat(2) { trace.markOnce("audio_output_advancing") }

        assertEquals(3, logs.size)
        assertTrue(logs[0].contains("+0ms stage=asr_speech_stopped"))
        assertTrue(logs[1].contains("+20ms stage=asr_final"))
        assertEquals(1, logs.map { it.substringBefore(' ') }.distinct().size)
    }

    @Test
    fun logsOnlyFirstNonemptyTextPerStageWithoutRetainingOrPrintingItsContent() {
        val logs = mutableListOf<String>()
        val trace = GenerationTimingTrace("test", logs::add)
        val empty = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        val content = "private text that must not enter logs"
        val reply = empty.copy(parts = listOf(UIMessagePart.Text(content)))

        trace.firstText("received", empty)
        repeat(1000) { trace.firstText("received", reply) }
        trace.firstText("published", reply)
        trace.mark("completed", reply.id.toString(), reply.textCharacterCount())

        assertEquals(3, logs.size)
        assertTrue(logs.first().contains("stage=received"))
        assertTrue(logs.all { it.contains("chars=${content.length}") })
        assertFalse(logs.any { it.contains(content) })
    }

    @Test
    fun finishWritesOneGenerationSummaryWithRequestOutcome() {
        val summaries = mutableListOf<Map<DiagnosticField, DiagnosticValue>>()
        val startedAt = System.nanoTime() - 100_000_000L
        val trace = GenerationTimingTrace(
            scope = "test",
            startedAt = startedAt,
            recordSummary = { summaries.add(it) },
        )

        trace.finish(
            source = "Normal",
            modelId = "123e4567-e89b-12d3-a456-426614174000",
            result = "failure",
            atNanos = startedAt + 250_000_000L,
        )
        trace.finish("VoiceCall", "another-model", "success", atNanos = startedAt + 500_000_000L)

        assertEquals(1, summaries.size)
        val fields = summaries.single()
        assertEquals(DiagnosticValue.EnumValue("generation_summary"), fields[DiagnosticField.STAGE])
        assertEquals(DiagnosticValue.EnumValue("Normal"), fields[DiagnosticField.SOURCE])
        assertEquals(
            DiagnosticValue.ModelIdValue("123e4567-e89b-12d3-a456-426614174000"),
            fields[DiagnosticField.MODEL_ID],
        )
        assertEquals(DiagnosticValue.NumberValue(250), fields[DiagnosticField.DURATION_MS])
        assertEquals(DiagnosticValue.EnumValue("failure"), fields[DiagnosticField.RESULT])
    }
}
