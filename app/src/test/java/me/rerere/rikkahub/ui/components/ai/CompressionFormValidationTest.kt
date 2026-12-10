package me.rerere.rikkahub.ui.components.ai

import org.junit.Assert.*
import org.junit.Test

class CompressionFormValidationTest {
    @Test
    fun `automatic compression rejects missing invalid and overflowing fields for both actions`() {
        for (compressNow in listOf(false, true)) {
            for (invalid in listOf("", "0", "-1", "abc", "1.5", " 80", "+80", "2147483648")) {
                assertTrue(validateCompressionForm(true, invalid, "32", compressNow).triggerError)
                assertTrue(validateCompressionForm(true, "80", invalid, compressNow).keepRecentError)
            }
            assertTrue(validateCompressionForm(true, "2147484", "32", compressNow).triggerError)
        }
    }

    @Test
    fun `manual confirmation requires retention and allows empty threshold`() {
        assertFalse(validateCompressionForm(false, "", "", true).isValid)
        val valid = validateCompressionForm(false, "", "1", true)
        assertTrue(valid.isValid)
        assertNull(valid.triggerTokens)
        assertEquals(1, valid.keepRecentMessages)
    }

    @Test
    fun `disabled automation may be saved without performing manual compression`() {
        val valid = validateCompressionForm(false, "", "", false)
        assertTrue(valid.isValid)
        assertNull(valid.keepRecentMessages)
        assertFalse(validateCompressionForm(false, "", "invalid", false).isValid)
    }

    @Test
    fun `valid automatic values retain exact user choices`() {
        for (compressNow in listOf(false, true)) {
            val valid = validateCompressionForm(true, "80", "47", compressNow)
            assertTrue(valid.isValid)
            assertEquals(80000, valid.triggerTokens)
            assertEquals(47, valid.keepRecentMessages)
        }
        assertTrue(validateCompressionForm(true, "1", "1", false).isValid)
    }

    @Test
    fun `k threshold is restored without rounding legacy thresholds down`() {
        assertEquals("", compressionTriggerTokensK(null))
        assertEquals("80", compressionTriggerTokensK(80_000))
        assertEquals("81", compressionTriggerTokensK(80_500))
        assertEquals("0", compressionTriggerTokensK(0))
    }

    @Test
    fun `k multiplication accepts integer boundary and rejects overflow`() {
        val maximum = validateCompressionForm(true, "2147483", "1", false)
        assertTrue(maximum.isValid)
        assertEquals(2_147_483_000, maximum.triggerTokens)
        assertFalse(validateCompressionForm(true, "2147484", "1", false).isValid)
        assertEquals(1000, validateCompressionForm(true, "1", "1", false).triggerTokens)
    }

}
