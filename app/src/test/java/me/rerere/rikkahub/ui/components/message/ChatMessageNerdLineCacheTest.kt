package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.TokenUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatMessageNerdLineCacheTest {
    @Test
    fun cacheDisplayDistinguishesMissingFromReportedZero() {
        assertNull(TokenUsage(promptTokens = 100).reportedCachedTokens)
        assertEquals(0, TokenUsage(promptTokens = 100, cachedTokensReported = true).reportedCachedTokens)
        assertEquals(20, TokenUsage(promptTokens = 100, cachedTokens = 20).reportedCachedTokens)
    }
}
