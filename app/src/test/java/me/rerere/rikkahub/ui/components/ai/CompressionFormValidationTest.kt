package me.rerere.rikkahub.ui.components.ai

import org.junit.Assert.*
import org.junit.Test

class CompressionFormValidationTest {
    @Test
    fun requiredSetupRejectsAnyMissingNumber() {
        assertFalse(validateCompressionForm("", "128", "80").isValid)
        assertFalse(validateCompressionForm("20", "", "80").isValid)
        assertFalse(validateCompressionForm("20", "128", "").isValid)
        val form = validateCompressionForm("20", "128", "80")
        assertTrue(form.isValid)
        assertEquals(128_000, form.manualContextTokens)
        assertEquals(80_000, form.triggerTokens)
        assertEquals(20, form.keepRecentMessages)
    }

    @Test
    fun `both save and compression require positive retention`() {
        for (invalid in listOf("", "0", "-1", "abc", "1.5", " 32", "+32", "2147483648")) {
            val result = validateCompressionForm(invalid, "128", "80")
            assertTrue(result.keepRecentError)
            assertFalse(result.isValid)
        }
        assertEquals(47, validateCompressionForm("47", "128", "80").keepRecentMessages)
    }

    @Test
    fun `window is required even if the model has a fallback`() {
        val result = validateCompressionForm("32", "", "80")
        assertFalse(result.isValid)
        assertNull(result.manualContextTokens)
        assertTrue(result.manualContextError)
    }

    @Test
    fun `manual window validates minimum digits and overflow`() {
        for (invalid in listOf("0", "15", "-16", "abc", "16.5", " 128", "+128", "2147484", "2147483648")) {
            assertTrue(validateCompressionForm("1", invalid, "80").manualContextError)
        }
        assertEquals(16_000, validateCompressionForm("1", "16", "80").manualContextTokens)
        assertEquals(2_147_483_000, validateCompressionForm("1", "2147483", "80").manualContextTokens)
    }

    @Test
    fun `all three numbers must pass together`() {
        assertTrue(validateCompressionForm("32", "128", "80").isValid)
        assertFalse(validateCompressionForm("32", "invalid", "80").isValid)
        assertFalse(validateCompressionForm("", "128", "80").isValid)
    }
    @Test
    fun `overflow correction accepts small windows without relaxing normal form`() {
        assertTrue(validateCompressionForm("32", "4", "80", minimumContextTokensK = 4).isValid)
        assertEquals(4000, validateCompressionForm("32", "4", "80", minimumContextTokensK = 4).manualContextTokens)
        assertTrue(validateCompressionForm("32", "3", "80", minimumContextTokensK = 4).manualContextError)
        assertTrue(validateCompressionForm("32", "4", "80").manualContextError)
    }

    @Test
    fun `reported window is conservative suggestion rather than old manual window`() {
        assertEquals("64", initialCompressionContextTokensK(256_000, 65_536, true))
        assertEquals("4", initialCompressionContextTokensK(null, 4096, true))
        assertEquals("", initialCompressionContextTokensK(256_000, null, true))
        assertEquals("256", initialCompressionContextTokensK(256_000, 65_536, false))
    }

    @Test
    fun `missing server limit placeholder stays conservative and bounded below`() {
        assertEquals("85", compressionContextPlaceholderK(100_000))
        assertEquals("16", compressionContextPlaceholderK(0))
        assertEquals("16", compressionContextPlaceholderK(-1000))
    }
    @Test
    fun `overflow correction also requires a threshold and explicit window`() {
        assertFalse(validateCompressionForm("32", "", "8", minimumContextTokensK = 4).isValid)
        assertFalse(validateCompressionForm("32", "4", "", minimumContextTokensK = 4).isValid)
    }

    @Test
    fun `auto compression trigger is required and validates whole numbers at least 8k`() {
        val blank = validateCompressionForm("32", "128", "")
        assertFalse(blank.isValid)
        assertNull(blank.triggerTokens)
        assertTrue(blank.triggerTokensError)

        val valid = validateCompressionForm("32", "128", triggerTokensK = "200")
        assertTrue(valid.isValid)
        assertEquals(200_000, valid.triggerTokens)
        assertFalse(valid.triggerTokensError)

        assertEquals(8_000, validateCompressionForm("32", "128", triggerTokensK = "8").triggerTokens)
        for (invalid in listOf("0", "7", "-8", "abc", "12.5", " 64", "+64", "2147484")) {
            val result = validateCompressionForm("32", "128", triggerTokensK = invalid)
            assertTrue("expected error for $invalid", result.triggerTokensError)
            assertFalse("expected invalid for $invalid", result.isValid)
        }
    }
}
