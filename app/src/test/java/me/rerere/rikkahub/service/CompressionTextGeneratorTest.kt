package me.rerere.rikkahub.service

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.CompressOpenAIConfig
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import kotlinx.datetime.LocalDate
import me.rerere.ai.ui.UIMessage
import org.junit.Test

class CompressionTextGeneratorTest {
    @Test
    fun `speaker names are trimmed and blank names use explicit fallbacks`() {
        assertEquals(CompressionSpeakers("小林", "莉卡"), CompressionSpeakers.from(" 小林 ", " 莉卡 "))
        assertEquals(CompressionSpeakers("用户", "助手"), CompressionSpeakers.from(" \n", "\t"))
    }

    @Test
    fun `compression projection labels both speakers without changing original messages`() {
        val messages = listOf(UIMessage.user("我只是开玩笑"), UIMessage.assistant("你说的那件事"))
        val projected = renderConversationCompressionMessages(messages, LocalDate.parse("2026-12-10"),
            CompressionSpeakers.from(" 小林 ", " 莉卡 ")).joinToString("\n")
        assertTrue(projected.contains("[小林]: 我只是开玩笑"))
        assertTrue(projected.contains("[莉卡]: 你说的那件事"))
        assertFalse(projected.contains("[USER]"))
        assertFalse(projected.contains("[ASSISTANT]"))
        assertEquals("我只是开玩笑", messages.first().toText())
        assertEquals("你说的那件事", messages.last().toText())
    }

    @Test
    fun `custom prompt without slots still receives names and fact quality rules`() {
        val prompt = renderCompressionPrompt(Settings.dummy().copy(compressPrompt = "Summarize: {content}"),
            "history", null, "", speakers = CompressionSpeakers.from("小林", "莉卡"))
        assertTrue(prompt.startsWith("Summarize: history"))
        assertTrue(prompt.contains("小林 = the historical user speaker"))
        assertTrue(prompt.contains("莉卡 = the historical assistant speaker"))
        assertTrue(prompt.contains("never guess"))
        assertTrue(prompt.contains("existing summaries and intermediate fact notes"))
        assertTrue(prompt.contains("玩笑、调侃、自嘲、反话、气话或一次性临时情绪"))
        assertTrue(prompt.contains("当时/临时情绪"))
    }

    @Test
    fun `default prompt renders name map and fact checks without unresolved slots or duplicated rules`() {
        val prompt = renderCompressionPrompt(Settings.dummy(), "history", null, "",
            speakers = CompressionSpeakers.from("小林", "莉卡"))
        assertTrue(prompt.contains("小林 = the historical user speaker"))
        assertTrue(prompt.contains("莉卡 = the historical assistant speaker"))
        assertEquals(1, Regex("Fact quality rules:").findAll(prompt).count())
        assertEquals(1, Regex("Speaker identity rules:").findAll(prompt).count())
        listOf("{speaker_rules}", "{fact_quality_rules}", "{user_name}", "{assistant_name}").forEach {
            assertFalse(prompt.contains(it))
        }
    }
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

        val prompt = renderCompressionPrompt(
            settings = settings,
            content = "conversation text",
            targetTokens = 700,
            additionalContext = "preserve decisions",
            locale = "zh-CN",
        )
        assertTrue(prompt.startsWith("zh-CN|700|preserve decisions|conversation text"))
        assertTrue(prompt.contains("Fact quality rules:"))
        assertFalse(prompt.contains("Speaker identity rules:"))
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
