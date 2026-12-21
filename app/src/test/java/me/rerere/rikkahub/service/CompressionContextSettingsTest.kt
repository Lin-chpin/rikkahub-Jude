package me.rerere.rikkahub.service

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.datastore.keepManualContextWindowsFrom
import me.rerere.rikkahub.data.datastore.restoreManualContextWindows
import me.rerere.rikkahub.data.datastore.writeManualContextWindows
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.CompressOpenAIConfig
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.*
import org.junit.Test

class CompressionContextSettingsTest {
    private val chat = Model(modelId = "custom-chat")
    private val compression = Model(modelId = "custom-compression")
    private val settings = Settings(
        providers = listOf(ProviderSetting.OpenAI(models = listOf(chat, compression))),
        compressModelId = compression.id,
    )

    @Test
    fun `manual window is saved to compression model without changing chat model`() {
        val key = resolveCompressionContextBudget(settings, chat).targetKey
        val updated = settings.withCompressionContextLength(chat, key, 64_000, false)
        val models = updated.providers.single().models
        assertEquals(chat, models.first())
        assertEquals(64_000, models.last().contextLength)
        assertFalse(models.last().contextLengthFromApi)
        assertFalse(resolveCompressionContextBudget(updated, chat).showUnknownHintBadge)
    }

    @Test
    fun `independent API fallback confirmation leaves provider models intact`() {
        val independent = settings.copy(compressOpenAIConfig = CompressOpenAIConfig(enabled = true, modelId = "separate"))
        val key = resolveCompressionContextBudget(independent, chat).targetKey
        val updated = independent.withCompressionContextLength(chat, key, null, true)
        assertEquals(settings.providers, updated.providers)
        assertTrue(updated.compressOpenAIConfig.contextLengthFallbackConfirmed)
        assertFalse(resolveCompressionContextBudget(updated, chat).showUnknownHintBadge)
        assertEquals(128_000, resolveCompressionContextBudget(updated, chat).modelContextTokens)
    }

    @Test
    fun `chat overflow repair updates chat window while keeping independent compression model`() {
        val independent = settings.copy(compressOpenAIConfig = CompressOpenAIConfig(
            enabled = true, modelId = "separate", contextLength = 256_000, contextLengthFromApi = true,
        ))
        val updated = independent.withCompressionContextLength(chat, "model:${chat.id}", 64_000, false)
        assertEquals(64_000, updated.providers.single().models.first().contextLength)
        assertEquals(independent.compressOpenAIConfig, updated.compressOpenAIConfig)
        assertEquals(compression, updated.providers.single().models.last())
        assertEquals(48_000, chatModelSafetyTriggerTokens(updated.providers.single().models.first()))
    }

    @Test(expected = CancellationException::class)
    fun `dialog from previous target cannot overwrite newly selected model`() {
        val oldKey = resolveCompressionContextBudget(settings, chat).targetKey
        settings.copy(compressModelId = null).withCompressionContextLength(chat, oldKey, 64_000, false)
    }

    @Test
    fun manualWindowsSurviveColdReadAndProviderReplacementButCanBeCleared() {
        val key = resolveCompressionContextBudget(settings, chat).targetKey
        val saved = settings.withCompressionContextLength(chat, key, 150_000, false)
        val prefs = mutablePreferencesOf()
        prefs.writeManualContextWindows(saved)
        val cold = JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(settings))
            .restoreManualContextWindows(prefs)
        assertEquals(150_000, resolveCompressionContextBudget(cold, chat).modelContextTokens)
        val stale = settings.copy(providers = listOf(settings.providers.single().copyProvider(
            models = listOf(chat, compression.copy(contextLength = 0)),
        )))
        val updated = stale.keepManualContextWindowsFrom(cold)
        assertTrue(resolveCompressionContextBudget(updated, chat).hasManualContextLength)
        val cleared = updated.withCompressionContextLength(chat, key, null, true).keepManualContextWindowsFrom(updated)
        prefs.writeManualContextWindows(cleared)
        assertTrue(prefs.asMap().isEmpty())
        assertFalse(resolveCompressionContextBudget(cleared, chat).hasManualContextLength)
    }

    @Test
    fun independentManualWindowIsScopedToItsEndpointAndModel() {
        val api = CompressOpenAIConfig(enabled = true, modelId = "custom", baseUrl = "https://example.org/private")
        val independent = settings.copy(compressOpenAIConfig = api)
        val key = resolveCompressionContextBudget(independent, chat).targetKey
        val saved = independent.withCompressionContextLength(chat, key, 96_000, false)
        val prefs = mutablePreferencesOf()
        prefs.writeManualContextWindows(saved)
        assertFalse(prefs.asMap().toString().contains("example.org"))
        val refreshed = independent.copy(compressOpenAIConfig = api.copy(contextLength = 64_000, contextLengthFromApi = true))
        assertEquals(96_000, refreshed.restoreManualContextWindows(prefs).compressOpenAIConfig.contextLength)
        assertNull(settings.copy(compressOpenAIConfig = api.copy(modelId = "other"))
            .restoreManualContextWindows(prefs).compressOpenAIConfig.contextLength)
        assertNull(settings.copy(compressOpenAIConfig = api.copy(baseUrl = "https://other.org"))
            .keepManualContextWindowsFrom(saved).compressOpenAIConfig.contextLength)
        prefs.writeManualContextWindows(settings)
        assertNull(independent.restoreManualContextWindows(prefs).compressOpenAIConfig.contextLength)
    }
}
