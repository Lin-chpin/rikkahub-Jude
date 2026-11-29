package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationStepLimitTest {
    @Test
    fun finalResponseAddsOneToolFreeRequestAfterConfiguredToolSteps() {
        val limit = GenerationStepLimit(maxToolSteps = 5, finalResponseAfterLimit = true)

        assertEquals(6, limit.requestCount)
        assertTrue((0 until 5).all(limit::allowsTools))
        assertFalse(limit.allowsTools(5))
        assertFalse(limit.allowsDynamicToolPrompt(5))
    }

    @Test
    fun ordinaryGenerationKeepsConfiguredRequestCount() {
        val limit = GenerationStepLimit(maxToolSteps = 5, finalResponseAfterLimit = false)

        assertEquals(5, limit.requestCount)
        assertTrue(limit.allowsTools(4))
        assertFalse(limit.allowsTools(5))
    }
}
