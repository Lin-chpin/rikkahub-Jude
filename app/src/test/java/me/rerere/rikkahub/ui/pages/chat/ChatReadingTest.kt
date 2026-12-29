package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatReadingTest {
    @Test
    fun visibleHistoryAndLoadingRowsAreNotTheEndOfTheList() {
        assertFalse(isChatTailVisible("history", 500, 800, 100))
        assertFalse(isChatTailVisible("LoadingIndicator", 690, 800, 100))
        assertFalse(isChatTailVisible(null, 0, 800, 0))
    }

    @Test
    fun normalComposerMustNotHideTheTail() {
        assertTrue(isChatTailVisible("ScrollBottomKey", 680, 800, 120))
        assertFalse(isChatTailVisible("ScrollBottomKey", 681, 800, 120))
    }

    @Test
    fun glassViewportAlreadyExcludesTheComposer() {
        assertTrue(isChatTailVisible("ScrollBottomKey", 680, 680, 0))
        assertFalse(isChatTailVisible("ScrollBottomKey", 681, 680, 0))
    }
}
