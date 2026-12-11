package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import me.rerere.ai.util.HttpException
import org.junit.Assert.*
import org.junit.Test

class CompressionRequestContextLimitTest {
    @Test
    fun `reported context windows parse documented wording without using requested token counts`() {
        val cases = mapOf(
            "maximum context length is 128,000 tokens, requested 150000" to 128_000,
            "Maximum Context Length Is 32768" to 32_768,
            "context window of 65536 tokens" to 65_536,
            "context_window is 200000" to 200_000,
            "context window: 1000000" to 1_000_000,
            "context_window=4096" to 4_096,
            "max input tokens is 16384" to 16_384,
            "maximum input token limit: 128,000" to 128_000,
            "max token of 8192" to 8_192,
            "maximum tokens limit = 262144" to 262_144,
            "maximum context length is 10000000" to 10_000_000,
        )
        cases.forEach { (message, expected) ->
            assertEquals(message, expected, IllegalArgumentException(message).extractReportedContextLimitTokens())
        }
    }

    @Test
    fun `unsupported ambiguous or malformed limits are not guessed`() {
        listOf(
            "context_length_exceeded", "too many tokens", "requested 128000 tokens",
            "context window of 128k", "context window of 4095", "context window of 10000001",
            "context window of 2147483648", "context window of 999999999999999999999",
            "context window of 128,00", "context window of 128000.5", "context window of -128000",
            "maximum output token limit is 4096", "max_tokens is 8192", "output token limit: 32768",
        ).forEach { message ->
            assertNull(message, IllegalArgumentException(message).extractReportedContextLimitTokens())
        }
    }

    @Test
    fun `cause traversal skips invalid candidates and terminates cyclic causes`() {
        val wrapped = IllegalStateException(
            "maximum context length is 1024",
            IllegalArgumentException("context window of 128,000"),
        )
        assertEquals(128_000, wrapped.extractReportedContextLimitTokens())
        assertEquals(64_000, IllegalArgumentException(
            "max tokens is 10000001; context window of 64000",
        ).extractReportedContextLimitTokens())
        val first = IllegalStateException("transport failed")
        val second = IllegalArgumentException("provider failed")
        first.initCause(second)
        second.initCause(first)
        assertNull(first.extractReportedContextLimitTokens())
        assertFalse(first.isCompressionContextLimit())
    }

    @Test
    fun `context classifier accepts input limits and explicit context errors`() {
        listOf(
            "max input tokens exceeded", "maximum input token limit is 32768",
            "context_window exceeds 128000", "context_length_exceeded",
            "maximum context length is 128000 with requested 120000 input and 16000 output tokens",
            "too many tokens", "token limit exceeded",
        ).forEach { message ->
            assertTrue(message, HttpException(message, statusCode = 400).isCompressionContextLimit())
        }
    }

    @Test
    fun `output limits cancellation and unrelated HTTP failures are not context overflow`() {
        listOf(
            "maximum output token limit is 4096", "completion token limit exceeded",
            "too many output tokens", "max_tokens exceeds token limit",
            "max_output_tokens token limit exceeded", "output length exceeds token limit",
        ).forEach { message ->
            assertFalse(message, HttpException(message, statusCode = 400).isCompressionContextLimit())
        }
        assertFalse(HttpException("maximum input token limit exceeded", statusCode = 429).isCompressionContextLimit())
        assertFalse(HttpException("maximum context length exceeded", statusCode = 503).isCompressionContextLimit())
        assertFalse(CancellationException("context window").isCompressionContextLimit())
        assertFalse(IllegalStateException("cancelled", CancellationException("context window")).isCompressionContextLimit())
    }
}
