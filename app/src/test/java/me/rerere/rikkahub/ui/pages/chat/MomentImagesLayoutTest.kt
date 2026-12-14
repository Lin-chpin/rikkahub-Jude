package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentImagesLayoutTest {
    @Test
    fun `grid columns follow WeChat Moments layout rules for 1 to 9 images`() {
        assertEquals(1, momentImageGridColumns(1))
        assertEquals(listOf(2), (1..2).chunked(momentImageGridColumns(2)).map { it.size })
        assertEquals(listOf(3), (1..3).chunked(momentImageGridColumns(3)).map { it.size })
        assertEquals(listOf(2, 2), (1..4).chunked(momentImageGridColumns(4)).map { it.size })
        assertEquals(listOf(3, 2), (1..5).chunked(momentImageGridColumns(5)).map { it.size })
        assertEquals(listOf(3, 3), (1..6).chunked(momentImageGridColumns(6)).map { it.size })
        assertEquals(listOf(3, 3, 1), (1..7).chunked(momentImageGridColumns(7)).map { it.size })
        assertEquals(listOf(3, 3, 2), (1..8).chunked(momentImageGridColumns(8)).map { it.size })
        assertEquals(listOf(3, 3, 3), (1..9).chunked(momentImageGridColumns(9)).map { it.size })
    }

    @Test
    fun `tile size stays compact, bounded, and fits three columns cleanly`() {
        val phoneWidth = 268f
        val phoneTile = momentImageTileSizeDp(phoneWidth)
        assertTrue(phoneTile > 56f && phoneTile <= 92f)
        assertTrue(phoneTile * 3f + 5f * 2f <= phoneWidth + 0.01f)

        assertEquals(92f, momentImageTileSizeDp(320f), 0.001f)
        assertEquals(92f, momentImageTileSizeDp(600f), 0.001f)
        assertEquals(56f, momentImageTileSizeDp(120f), 0.001f)
        assertEquals(56f, momentImageTileSizeDp(0f), 0.001f)
        assertEquals(56f, momentImageTileSizeDp(Float.NaN), 0.001f)
    }
}
