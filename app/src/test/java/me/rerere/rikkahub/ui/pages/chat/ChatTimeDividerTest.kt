package me.rerere.rikkahub.ui.pages.chat

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTimeDividerTest {
    private val utc = TimeZone.UTC

    @Test
    fun `first message always shows a divider`() {
        assertTrue(shouldShowImessageTimeDivider(null, LocalDateTime(2026, 12, 11, 12, 0), utc))
    }

    @Test
    fun `exactly thirty minutes shows divider while twenty nine does not`() {
        val previous = LocalDateTime(2026, 12, 11, 12, 0)
        assertFalse(shouldShowImessageTimeDivider(previous, LocalDateTime(2026, 12, 11, 12, 29), utc))
        assertTrue(shouldShowImessageTimeDivider(previous, LocalDateTime(2026, 12, 11, 12, 30), utc))
        assertFalse(shouldShowImessageTimeDivider(previous, LocalDateTime(2026, 12, 11, 11, 59), utc))
    }

    @Test
    fun `gap uses elapsed time across midnight and year boundaries`() {
        val previous = LocalDateTime(2026, 12, 31, 23, 50)
        assertFalse(shouldShowImessageTimeDivider(previous, LocalDateTime(2027, 1, 1, 0, 19), utc))
        assertTrue(shouldShowImessageTimeDivider(previous, LocalDateTime(2027, 1, 1, 0, 20), utc))
    }

    @Test
    fun `time formatting distinguishes today yesterday same year and earlier years`() {
        val now = LocalDateTime(2026, 12, 11, 22, 2)
        assertEquals("22:02", formatImessageTimeDivider(now, now))
        assertEquals("昨天 21:10", formatImessageTimeDivider(LocalDateTime(2026, 12, 10, 21, 10), now))
        assertEquals("2月3日 01:05", formatImessageTimeDivider(LocalDateTime(2026, 2, 3, 1, 5), now))
        assertEquals("2025年12月30日 08:09", formatImessageTimeDivider(LocalDateTime(2025, 12, 30, 8, 9), now))
    }

    @Test
    fun `yesterday label follows calendar date across new year`() {
        assertEquals("昨天 23:50", formatImessageTimeDivider(LocalDateTime(2026, 12, 31, 23, 50), LocalDateTime(2027, 1, 1, 0, 10)))
    }
}
