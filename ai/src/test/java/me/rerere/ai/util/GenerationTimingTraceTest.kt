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
    fun realElapsedIncludesSuspendWithoutChangingActiveTiming() {
        val events = mutableListOf<String>()
        val trace = GenerationTimingTrace("test", emit = { events.add(it) }, startedAt = 0L,
            elapsedStart = 100L, elapsedClock = { 10657L })
        trace.mark("model_prepared", atNanos = 5_863_000_000L)
        assertTrue(events.single().contains("+5863ms stage=model_prepared elapsedMs=10557"))
    }

    @Test
    fun outputRateExcludesWaitingAndSurvivesMessageRoundTrip() {
        val trace = GenerationTimingTrace("chat", emit = {}, startedAt = 0, recordSummary = {})
        trace.mark("provider_first_chunk_consumed", atNanos = 900_000_000)
        trace.firstText("provider_text_consumed", null, 1, 6_378_000_000)
        trace.tokenUsage(TokenUsage(completionTokens = 22))
        trace.finish("Normal", "model", "success", 7_103_000_000)
        val message = UIMessage.assistant("reply").copy(outputTiming = trace.outputTiming)
        val saved = Json.decodeFromString<UIMessage>(Json.encodeToString(UIMessage.serializer(), message))
        val output = checkNotNull(saved.outputTiming)
        assertEquals(725L, output.durationMillis)
        assertEquals(30.34, checkNotNull(output.tokensPerSecond()), 0.01)
        val legacy = Json.decodeFromString<UIMessage>("""{"role":"assistant","parts":[]}""")
        assertEquals(null, legacy.outputTiming)
    }

    @Test
    fun noArtificialRateForMissingOrFailedSamples() {
        for (case in listOf("no_text", "no_tokens", "instant", "failure")) {
            val trace = GenerationTimingTrace("chat", emit = {}, startedAt = 0, recordSummary = {})
            if (case != "no_text") trace.firstText("provider_text_consumed", null, 1, 100_000_000)
            if (case != "no_tokens") trace.tokenUsage(TokenUsage(completionTokens = 20))
            trace.finish("Normal", "model", if (case == "failure") "failure" else "success",
                if (case == "instant") 100_000_000 else 300_000_000)
            assertEquals(null, trace.outputTiming)
        }
    }

    @Test
    fun separatesProviderTextFromFirstChunkAndEmissionWithoutCountingPreviousTurns() {
        val logs = mutableListOf<String>()
        val summaries = mutableListOf<Map<DiagnosticField, DiagnosticValue>>()
        val request = GenerationRequestCorrelation(null, 9, 1)
        val response = GenerationResponseDiagnostics(request, "model")
        val trace = GenerationTimingTrace(
            scope = "test", startedAt = 0, emit = logs::add, request = request,
            response = response, recordSummary = { summaries.add(it) },
        )
        trace.audioPrepared(32, 17, 1, 1)
        trace.mark("provider_first_chunk_consumed", atNanos = 100_000_000)
        trace.firstText("text_before_transforms", null, 99, 105_000_000)
        trace.firstText("provider_text_consumed", null, 0, 150_000_000)
        trace.firstText("provider_text_consumed", null, 1, 250_000_000)
        trace.firstText("text_event_emitted", null, 1, 260_000_000)
        trace.firstText("provider_text_consumed", null, 9, 340_000_000)
        trace.tokenUsage(TokenUsage(completionTokens = 8))
        trace.tokenUsage(TokenUsage(promptTokens = 4))
        trace.finish("Normal", "private-model", "success", 450_000_000)
        val fields = summaries.single()
        assertEquals(response.summary()[DiagnosticField.STEP_ID], fields[DiagnosticField.STEP_ID])
        assertEquals(DiagnosticValue.NumberValue(trace.stepId), fields[DiagnosticField.STEP_ID])
        assertEquals(DiagnosticValue.NumberValue(100), fields[DiagnosticField.FIRST_CHUNK_MS])
        assertEquals(DiagnosticValue.NumberValue(250), fields[DiagnosticField.FIRST_TOKEN_MS])
        assertEquals(DiagnosticValue.NumberValue(260), fields[DiagnosticField.FIRST_EMITTED_TEXT_MS])
        assertEquals(DiagnosticValue.NumberValue(200), fields[DiagnosticField.AFTER_FIRST_TOKEN_MS])
        assertEquals(DiagnosticValue.NumberValue(8), fields[DiagnosticField.OUTPUT_TOKENS])
        assertEquals(DiagnosticValue.NumberValue(32), fields[DiagnosticField.AUDIO_PREPARE_MS])
        assertEquals(DiagnosticValue.NumberValue(17), fields[DiagnosticField.AUDIO_HISTORY_HITS])
        assertEquals(DiagnosticValue.NumberValue(1), fields[DiagnosticField.AUDIO_HISTORY_MISSES])
        assertEquals(DiagnosticValue.NumberValue(1), fields[DiagnosticField.DIRECT_AUDIO_COUNT])
        assertTrue(logs.last().contains("step_id=${trace.stepId}"))
        assertFalse(logs.last().contains("private-model"))
    }

    @Test
    fun failedCallWithoutProviderTextDoesNotInventTimingOrOutput() {
        val trace = GenerationTimingTrace(
            scope = "test", startedAt = 123, emit = {}, request = GenerationRequestCorrelation(null, 3, 0),
            recordSummary = { fields ->
                assertEquals(DiagnosticValue.NumberValue(123), fields[DiagnosticField.STEP_ID])
                assertEquals(DiagnosticValue.NotReported, fields[DiagnosticField.OUTPUT_TOKENS])
                assertFalse(DiagnosticField.FIRST_TOKEN_MS in fields)
                assertFalse(DiagnosticField.FIRST_EMITTED_TEXT_MS in fields)
                assertFalse(DiagnosticField.AFTER_FIRST_TOKEN_MS in fields)
            },
        )
        trace.firstText("text_event_emitted", null, 21)
        trace.finish("VoiceCall", "model", "failure")
    }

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
        assertEquals(DiagnosticValue.NumberValue(0), fields[DiagnosticField.AUDIO_BYTES])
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
