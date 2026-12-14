package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.handleMessageChunk
import me.rerere.ai.util.GenerationRequestCorrelation
import me.rerere.ai.util.GenerationResponseDiagnostics
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticValue
import org.junit.Assert.*
import org.junit.Test

class ServerFinishTest {
    private fun terminal(code: String?) = MessageChunk("id", "model", listOf(UIMessageChoice(0, null, null, code)))

    @Test
    fun terminalFramePreservesBodyAndDiagnosticReason() {
        val messages = listOf(UIMessage.user("question"), UIMessage.assistant("partial"))
        for (reason in listOf("SAFETY", "MAX_TOKENS", "PROHIBITED_CONTENT", "length", "content_filter")) {
            val chunk = terminal(reason)
            val result = messages.handleMessageChunk(chunk).last()
            assertEquals(messages.last().parts, result.parts)
            assertEquals(reason.uppercase(), result.interruptedBy)
            val diagnostics = GenerationResponseDiagnostics(GenerationRequestCorrelation(null, 1, 0), "test")
            diagnostics.consumed(chunk, 0)
            val field = diagnostics.summary()[DiagnosticField.FINISH_REASON] as DiagnosticValue.EnumValue
            assertEquals(reason.uppercase(), field.value)
        }
        assertEquals("SAFETY", messages.take(1).handleMessageChunk(terminal("SAFETY")).last().interruptedBy)
        for (reason in listOf(null, "unknown", "STOP", "tool_calls", "end_turn")) {
            assertEquals(messages, messages.handleMessageChunk(terminal(reason)))
        }
    }
}
