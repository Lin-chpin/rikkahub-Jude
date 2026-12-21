package me.rerere.rikkahub.ui.components.ai

import org.junit.Assert.*
import org.junit.Test

class CompressionFormValidationTest {
    @Test
    fun `both save and compression require positive retention`() {
        for (invalid in listOf("", "0", "-1", "abc", "1.5", " 32", "+32", "2147483648")) {
            val result = validateCompressionForm(invalid, "", true)
            assertTrue(result.keepRecentError)
            assertFalse(result.isValid)
        }
        assertEquals(47, validateCompressionForm("47", "", true).keepRecentMessages)
    }

    @Test
    fun `unknown window can be left blank to confirm fallback`() {
        val result = validateCompressionForm("32", "", true)
        assertTrue(result.isValid)
        assertNull(result.manualContextTokens)
        assertFalse(result.manualContextError)
    }

    @Test
    fun `manual window validates minimum digits and overflow`() {
        for (invalid in listOf("0", "15", "-16", "abc", "16.5", " 128", "+128", "2147484", "2147483648")) {
            assertTrue(validateCompressionForm("1", invalid, true).manualContextError)
        }
        assertEquals(16_000, validateCompressionForm("1", "16", true).manualContextTokens)
        assertEquals(2_147_483_000, validateCompressionForm("1", "2147483", true).manualContextTokens)
    }

    @Test
    fun `hidden manual field never blocks known model window`() {
        val result = validateCompressionForm("1", "invalid", false)
        assertTrue(result.isValid)
        assertNull(result.manualContextTokens)
    }
    @Test
    fun `overflow correction accepts small windows without relaxing normal form`() {
        assertTrue(validateCompressionForm("32", "4", true, minimumContextTokensK = 4).isValid)
        assertEquals(4000, validateCompressionForm("32", "4", true, minimumContextTokensK = 4).manualContextTokens)
        assertTrue(validateCompressionForm("32", "3", true, minimumContextTokensK = 4).manualContextError)
        assertTrue(validateCompressionForm("32", "4", true).manualContextError)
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
    fun `overflow repair requires explicit window while ordinary fallback remains optional`() {
        val forced = validateCompressionForm("32", "", true, minimumContextTokensK = 4, manualContextRequired = true)
        assertTrue(forced.manualContextError)
        assertFalse(forced.isValid)
        assertTrue(validateCompressionForm("32", "", true).isValid)
    }

    @Test
    fun `auto compression trigger is optional and validates whole numbers at least 8k`() {
        val blank = validateCompressionForm("32", "", false, triggerTokensK = "")
        assertTrue(blank.isValid)
        assertNull(blank.triggerTokens)
        assertFalse(blank.triggerTokensError)

        val valid = validateCompressionForm("32", "", false, triggerTokensK = "200")
        assertTrue(valid.isValid)
        assertEquals(200_000, valid.triggerTokens)
        assertFalse(valid.triggerTokensError)

        assertEquals(8_000, validateCompressionForm("32", "", false, triggerTokensK = "8").triggerTokens)
        for (invalid in listOf("0", "7", "-8", "abc", "12.5", " 64", "+64", "2147484")) {
            val result = validateCompressionForm("32", "", false, triggerTokensK = invalid)
            assertTrue("expected error for $invalid", result.triggerTokensError)
            assertFalse("expected invalid for $invalid", result.isValid)
        }
    }
}
