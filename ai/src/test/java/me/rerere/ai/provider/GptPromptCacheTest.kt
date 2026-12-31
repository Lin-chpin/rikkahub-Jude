package me.rerere.ai.provider

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GptPromptCacheTest {
    @Test
    fun `compares GPT major and minor versions numerically`() {
        listOf("gpt-6.2", "gpt-6.10", "gpt-7", "gpt-7.0", "gpt-10.1").forEach { id ->
            assertTrue(id, supportsGptPromptCache(id))
        }
        listOf("gpt-5.20", "gpt-6", "gpt-6.0", "gpt-6.1", "openai/gpt-6.1-mini").forEach { id ->
            assertFalse(id, supportsGptPromptCache(id))
        }
    }

    @Test
    fun `accepts namespaced IDs and model variants regardless of case`() {
        listOf(
            "openai/gpt-6.3-astra",
            "GPT-6.2-Mini",
            "gateway/OpenAI/GPT-6.2-2026-12-01",
            "openai/gpt-6.2:free",
            "gpt-7-pro",
        ).forEach { id ->
            assertTrue(id, supportsGptPromptCache(id))
        }
    }

    @Test
    fun `rejects lookalikes and malformed model IDs`() {
        listOf(
            "", "gpt-latest", "gpt-oss-120b", "claude-7", "chatgpt-6.2", "my-gpt-6.2",
            "gpt-6.2/other", "openai//gpt-6.2", "GPT 6.2", "gpt-6.2 ", "gpt-6.2beta",
            "gpt-06.2", "gpt-6.02", "gpt-6..2", "gpt-6.2.1", "gpt-6.2-", "gpt-7.",
            "gpt-999999999999", "gpt-7.999999999999",
        ).forEach { id ->
            assertFalse(id, supportsGptPromptCache(id))
        }
    }
}
