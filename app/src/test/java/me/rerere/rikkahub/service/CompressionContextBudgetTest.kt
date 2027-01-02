package me.rerere.rikkahub.service

import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.CompressOpenAIConfig
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.AutoCompressConfig
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class CompressionContextBudgetTest {
    private val settings = Settings(providers = emptyList())

    @Test fun safeLimitIsAppliedToTheWindowOnlyOnce() {
        val config = AutoCompressConfig(triggerTokens = 150_000)
        for ((window, maximum) in listOf(272_000 to 231_200, 150_000 to 127_500, 64_000 to 48_000, 24_000 to 8_000)) {
            val chat = Model(contextLength = window)
            val budget = resolveCompressionContextBudget(settings, chat, config)
            assertEquals(maximum, budget.autoCompressTriggerTokens)
            assertEquals(minOf(150_000, maximum), effectiveAutoCompressionTriggerTokens(budget, chatModelSafetyTriggerTokens(chat), config))
            assertEquals(maximum, effectiveAutoCompressionTriggerTokens(budget, null, config.copy(triggerTokens = maximum)))
        }
    }

    @Test
    fun `startup placeholder never asks to identify a model`() {
        for (model in listOf(null, Model(modelId = "custom-relay"))) {
            val budget = resolveCompressionContextBudget(Settings.dummy(), model)
            assertFalse(budget.showUnknownHintBadge)
            assertFalse(budget.showManualContextField)
        }
    }

    @Test
    fun `no selected or compression model is not an unknown model`() {
        val budget = resolveCompressionContextBudget(settings, null)
        assertEquals("chat:unavailable", budget.targetKey)
        assertFalse(budget.showUnknownHintBadge)
        assertFalse(budget.showManualContextField)
    }

    @Test
    fun `unknown model uses safe 128k fallback until confirmed or filled`() {
        val model = Model(modelId = "custom-relay")
        val unknown = resolveCompressionContextBudget(settings, model)
        assertEquals(128_000, unknown.modelContextTokens)
        assertEquals(108_800, unknown.autoCompressTriggerTokens)
        assertFalse(unknown.isAutoResolved)
        assertFalse(unknown.hasManualContextLength)
        assertTrue(unknown.showUnknownHintBadge)
        assertTrue(unknown.showManualContextField)
        val confirmed = resolveCompressionContextBudget(settings, model.copy(contextLengthFallbackConfirmed = true))
        assertEquals(128_000, confirmed.modelContextTokens)
        assertFalse(confirmed.showUnknownHintBadge)
        assertTrue(confirmed.showManualContextField)
        assertEquals(unknown.targetKey, confirmed.targetKey)
    }

    @Test
    fun `manual window replaces fallback and remains editable`() {
        val model = Model(modelId = "custom-relay", contextLength = 64_000)
        val budget = resolveCompressionContextBudget(settings, model)
        assertEquals(64_000, budget.modelContextTokens)
        assertEquals(48_000, budget.autoCompressTriggerTokens)
        assertTrue(budget.hasManualContextLength)
        assertFalse(budget.isAutoResolved)
        assertFalse(budget.showUnknownHintBadge)
        assertTrue(budget.showManualContextField)
    }

    @Test
    fun `API window overrides registry and suppresses manual entry`() {
        val model = Model(modelId = "gpt-4o", contextLength = 64_000, contextLengthFromApi = true)
        val budget = resolveCompressionContextBudget(settings, model)
        assertEquals(64_000, budget.modelContextTokens)
        assertTrue(budget.isAutoResolved)
        assertFalse(budget.hasManualContextLength)
        assertFalse(budget.showUnknownHintBadge)
        assertFalse(budget.showManualContextField)
    }

    @Test
    fun `known model IDs without API or manual window fall back to 128k and ask for manual entry`() {
        val budget = resolveCompressionContextBudget(settings, Model(modelId = "gemini-2.5-pro"))
        assertEquals(128_000, budget.modelContextTokens)
        assertEquals(108_800, budget.autoCompressTriggerTokens)
        assertFalse(budget.isAutoResolved)
        assertFalse(budget.hasManualContextLength)
        assertTrue(budget.showUnknownHintBadge)
        assertTrue(budget.showManualContextField)
    }

    @Test
    fun `old serialized model window is a manual value and overrides registry`() {
        val model = Json.decodeFromString<Model>("""{"modelId":"gpt-4o","contextLength":32000}""")
        val budget = resolveCompressionContextBudget(settings, model)
        assertFalse(model.contextLengthFromApi)
        assertFalse(model.contextLengthFallbackConfirmed)
        assertEquals(32_000, budget.modelContextTokens)
        assertTrue(budget.hasManualContextLength)
        assertEquals(16_000, budget.autoCompressTriggerTokens)
    }

    @Test
    fun `zero or negative windows do not qualify as API or manual metadata`() {
        for (invalid in listOf(0, -1, Int.MIN_VALUE)) {
            val unknown = Model(modelId = "custom-relay", contextLength = invalid, contextLengthFromApi = true)
            val fallback = resolveCompressionContextBudget(settings, unknown)
            assertEquals(128_000, fallback.modelContextTokens)
            assertFalse(fallback.isAutoResolved)
            assertFalse(fallback.hasManualContextLength)
            assertTrue(fallback.showUnknownHintBadge)
            assertNull(chatModelSafetyTriggerTokens(unknown))
            val known = resolveCompressionContextBudget(settings, unknown.copy(modelId = "gpt-4o"))
            assertEquals(128_000, known.modelContextTokens)
            assertFalse(known.isAutoResolved)
            assertTrue(known.showUnknownHintBadge)
        }
    }

    @Test
    fun `global compression model takes precedence over the conversation chat model`() {
        val chat = Model(modelId = "conversation-chat", contextLength = 64_000)
        val global = Model(modelId = "global-compression", contextLength = 256_000)
        val configured = settings.copy(
            providers = listOf(ProviderSetting.OpenAI(models = listOf(global))),
            compressModelId = global.id,
        )
        assertEquals(global, resolveCompressionModel(configured, chat))
        assertEquals(217_600, resolveCompressionContextBudget(configured, chat).autoCompressTriggerTokens)
        assertEquals(chat, resolveCompressionModel(configured.copy(compressModelId = Uuid.random()), chat))
        assertEquals(chat, resolveCompressionModel(settings, chat))
    }

    @Test
    fun `independent API chooses its own model and metadata before global or chat models`() {
        val chat = Model(modelId = "conversation-chat", contextLength = 32_000)
        val global = Model(modelId = "global-compression", contextLength = 256_000)
        val configured = settings.copy(
            providers = listOf(ProviderSetting.OpenAI(models = listOf(global))),
            compressModelId = global.id,
            compressOpenAIConfig = CompressOpenAIConfig(
                enabled = true, modelId = " independent-model ", baseUrl = "https://relay.example/v1/",
                contextLength = 64_000, contextLengthFromApi = true,
            ),
        )
        val model = resolveCompressionModel(configured, chat)!!
        assertEquals("independent-model", model.modelId)
        assertEquals(64_000, model.contextLength)
        assertTrue(model.contextLengthFromApi)
        val budget = resolveCompressionContextBudget(configured, chat)
        assertEquals(64_000, budget.modelContextTokens)
        assertEquals(48_000, budget.autoCompressTriggerTokens)
        assertTrue(budget.isAutoResolved)
        assertTrue(budget.targetKey.contains("independent-model"))
        assertNotEquals(budget.targetKey, resolveCompressionContextBudget(
            configured.copy(compressOpenAIConfig = configured.compressOpenAIConfig.copy(baseUrl = "https://other.example/v1")), chat,
        ).targetKey)
        assertEquals(global, resolveCompressionModel(configured.copy(
            compressOpenAIConfig = configured.compressOpenAIConfig.copy(enabled = false),
        ), chat))
        assertEquals(global, resolveCompressionModel(configured.copy(
            compressOpenAIConfig = configured.compressOpenAIConfig.copy(modelId = " "),
        ), chat))
    }

    @Test
    fun `independent unknown model never inherits the base model window`() {
        val chat = Model(modelId = "gpt-4.1", contextLength = 1_000_000)
        val api = CompressOpenAIConfig(enabled = true, modelId = "custom-compression", contextLengthFallbackConfirmed = true)
        val budget = resolveCompressionContextBudget(settings.copy(compressOpenAIConfig = api), chat)
        assertEquals(128_000, budget.modelContextTokens)
        assertFalse(budget.hasManualContextLength)
        assertFalse(budget.isAutoResolved)
        assertFalse(budget.showUnknownHintBadge)
        assertTrue(budget.showManualContextField)
        assertEquals("custom-compression", resolveCompressionModel(settings.copy(compressOpenAIConfig = api), null)?.modelId)
    }

    @Test
    fun `server reported tiny windows retain output room below the normal minimum trigger`() {
        val fourK = resolveCompressionContextBudget(settings, Model(modelId = "tiny", contextLength = 4_000))
        val eightK = resolveCompressionContextBudget(settings, Model(modelId = "tiny", contextLength = 8_000))
        assertEquals(3_400, fourK.autoCompressTriggerTokens)
        assertEquals(6_800, eightK.autoCompressTriggerTokens)
        assertEquals(3_400, chatModelSafetyTriggerTokens(Model(contextLength = 4_000)))
        assertEquals(6_800, chatModelSafetyTriggerTokens(Model(contextLength = 8_000)))
    }

    @Test
    fun `small model headroom uses the minimum trigger and unknown chat has no extra limit`() {
        assertEquals(8_000, chatModelSafetyTriggerTokens(Model(contextLength = 16_000)))
        assertEquals(16_000, chatModelSafetyTriggerTokens(Model(contextLength = 32_000)))
        assertEquals(48_000, chatModelSafetyTriggerTokens(Model(contextLength = 64_000)))
        assertNull(chatModelSafetyTriggerTokens(Model(modelId = "gpt-4o")))
        assertNull(chatModelSafetyTriggerTokens(Model(modelId = "custom-relay")))
        assertNull(chatModelSafetyTriggerTokens(null))
    }
}
