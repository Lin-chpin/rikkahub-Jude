package me.rerere.rikkahub.ui.hooks

import org.junit.Assert.assertEquals
import org.junit.Test

class ImeAutoScrollerTest {
    @Test
    fun `only opening the keyboard requests a compensating scroll`() {
        assertEquals(280f, imeOpeningScrollDelta(previousHeight = 0, currentHeight = 280), 0f)
        assertEquals(0f, imeOpeningScrollDelta(previousHeight = 280, currentHeight = 304), 0f)
        assertEquals(0f, imeOpeningScrollDelta(previousHeight = 304, currentHeight = 280), 0f)
        assertEquals(0f, imeOpeningScrollDelta(previousHeight = 280, currentHeight = 0), 0f)
    }
}
