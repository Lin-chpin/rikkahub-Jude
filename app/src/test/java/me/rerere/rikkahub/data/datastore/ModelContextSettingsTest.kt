package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.Model
import org.junit.Assert.*
import org.junit.Test

class ModelContextSettingsTest {
    private val fetched = Model(modelId = "custom", contextLength = 256_000, contextLengthFromApi = true)

    @Test
    fun `refresh fills missing windows and updates API metadata without changing identity`() {
        val saved = Model(modelId = "custom", contextLengthFallbackConfirmed = true)
        val updated = saved.withFetchedContextLength(fetched)
        assertEquals(saved.id, updated.id)
        assertEquals(256_000, updated.contextLength)
        assertTrue(updated.contextLengthFromApi)
        assertTrue(updated.contextLengthFallbackConfirmed)
        assertEquals(512_000, updated.withFetchedContextLength(fetched.copy(contextLength = 512_000)).contextLength)
    }

    @Test
    fun `refresh preserves manual overrides and ignores other models or invalid windows`() {
        val saved = Model(modelId = "custom", contextLength = 64_000)
        assertSame(saved, saved.withFetchedContextLength(fetched))
        val missing = saved.copy(contextLength = null)
        assertSame(missing, missing.withFetchedContextLength(fetched.copy(modelId = "other")))
        assertSame(missing, missing.withFetchedContextLength(fetched.copy(contextLength = 0)))
        assertSame(missing, missing.withFetchedContextLength(fetched.copy(contextLength = null)))
    }

    @Test
    fun `independent API selection resets previous model window and fallback confirmation`() {
        val previous = CompressOpenAIConfig(modelId = "previous", contextLength = 32_000, contextLengthFallbackConfirmed = true)
        val updated = previous.withSelectedModelContext(fetched)
        assertEquals("custom", updated.modelId)
        assertEquals(256_000, updated.contextLength)
        assertTrue(updated.contextLengthFromApi)
        assertFalse(updated.contextLengthFallbackConfirmed)
        assertNull(previous.withSelectedModelContext(fetched.copy(contextLength = null)).contextLength)
    }

    @Test
    fun `same independent model retains user window across refresh`() {
        val config = CompressOpenAIConfig(modelId = "custom", contextLength = 64_000)
        assertSame(config, config.withSelectedModelContext(fetched))
        assertEquals(256_000, config.copy(contextLengthFromApi = true).withSelectedModelContext(fetched).contextLength)
    }
}
