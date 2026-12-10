package me.rerere.rikkahub.service

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.CompressOpenAIConfig
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CompressionTextGeneratorTest {
    @Test
    fun `custom prompt retains budget and refinement instructions without placeholders`() {
        val prompt = renderCompressionPrompt(Settings.dummy().copy(compressPrompt = "My style: {content}"),
            "summary", 1000, "ignored internal style",
            requiredInstructions = "2500 tokens; exceeds target by 1500 tokens")
        org.junit.Assert.assertTrue(prompt.startsWith("My style: summary"))
        org.junit.Assert.assertTrue(prompt.contains("1000 tokens"))
        org.junit.Assert.assertTrue(prompt.contains("1500 tokens"))
    }

    @Test
    fun `custom prompt omission of additional context is respected for shared call summaries`() {
        val prompt = renderCompressionPrompt(Settings.dummy().copy(compressPrompt = "List: {content}"),
            "summary", 1000, "Only write a paragraph")
        org.junit.Assert.assertFalse(prompt.contains("Only write a paragraph"))
    }

    @Test
    fun `chat compression retires legacy target placeholder without imposing a token budget`() {
        val prompt = renderCompressionPrompt(Settings.dummy().copy(
            compressPrompt = "{locale}|{target_tokens}|{additional_context}|{content}"),
            "history", null, "", locale = "zh-CN")
        org.junit.Assert.assertTrue(prompt.contains("history"))
        org.junit.Assert.assertFalse(prompt.contains("{target_tokens}"))
        org.junit.Assert.assertFalse(prompt.contains("{additional_context}"))
        org.junit.Assert.assertFalse(prompt.contains("1000"))
        org.junit.Assert.assertFalse(prompt.contains("Summary budget"))
    }

    @Test
    fun `thinking is removed including unfinished blocks`() {
        assertEquals("summary", cleanCompressionSummary("<think>secret\nthought</think>summary"))
        assertEquals("summary", cleanCompressionSummary("summary<THINK>unfinished"))
        assertEquals("", cleanCompressionSummary("<think>only reasoning</think>"))
    }

    @Test
    fun `shared prompt renderer applies the current compression template`() {
        val settings = Settings.dummy().copy(
            compressPrompt = "{locale}|{target_tokens}|{additional_context}|{content}",
        )

        assertEquals(
            "zh-CN|700|preserve decisions|conversation text",
            renderCompressionPrompt(
                settings = settings,
                content = "conversation text",
                targetTokens = 700,
                additionalContext = "preserve decisions",
                locale = "zh-CN",
            ),
        )
    }

    @Test
    fun `shared compression model and API overrides honor settings`() {
        val model = Model(modelId = "original-model")
        val provider = ProviderSetting.OpenAI(apiKey = "original-key")
        val disabled = CompressOpenAIConfig()
        val enabled = CompressOpenAIConfig(
            enabled = true,
            modelId = " replacement-model ",
            apiKey = "replacement-key",
            baseUrl = "https://compression.example/v1",
            chatCompletionsPath = "/chat/completions",
            useResponseApi = true,
        )

        assertSame(model, model.withCompressionModelOverride(disabled))
        assertSame(provider, provider.withCompressionApiOverride(disabled))
        assertEquals("replacement-model", model.withCompressionModelOverride(enabled).modelId)
        val overriddenProvider = provider.withCompressionApiOverride(enabled) as ProviderSetting.OpenAI
        assertEquals("replacement-key", overriddenProvider.apiKey)
        assertEquals("https://compression.example/v1", overriddenProvider.baseUrl)
        assertEquals("/chat/completions", overriddenProvider.chatCompletionsPath)
        assertEquals(true, overriddenProvider.useResponseApi)
    }
}
