package me.rerere.rikkahub.ui.pages.chat

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompressedHistoryToggleTest {
    @Test fun coldFavoriteWaitsOnlyForUnloadedCompressedTarget() {
        val target = Uuid.random()
        val partial = Conversation.ofId(Uuid.random(), Uuid.random()).copy(
            compressedMessageNodeIds = setOf(target), hasUnloadedCompressedNodes = true, unloadedCompressedNodeCount = 1,
        )
        assertTrue(partial.activeCompressedMessageNodeIds.isEmpty())
        assertTrue(partial.needsHistoryForRoute(target))
        assertFalse(partial.needsHistoryForRoute(Uuid.random()))
        assertFalse(partial.copy(hasUnloadedCompressedNodes = false).needsHistoryForRoute(target))
    }

    @Test fun openingWaitsForHydrationAndScrollsOnlyOnce() {
        assertEquals(HistoryToggleAction.LOAD, historyToggleAction(true, true, true, false))
        assertEquals(HistoryToggleAction.SCROLL_TO_LATEST, historyToggleAction(true, true, false, false))
        assertEquals(HistoryToggleAction.NONE, historyToggleAction(false, true, false, false))
    }

    @Test fun closingDuringLoadDoesNotScrollAgainOnLateCompletion() {
        assertEquals(HistoryToggleAction.SCROLL_TO_LATEST, historyToggleAction(true, false, true, false))
        assertEquals(HistoryToggleAction.NONE, historyToggleAction(false, false, false, false))
        assertEquals(HistoryToggleAction.SCROLL_TO_LATEST, historyToggleAction(true, false, false, false))
    }

    @Test fun favoriteAndSearchTargetsKeepControlOfPosition() {
        assertEquals(HistoryToggleAction.LOAD, historyToggleAction(false, true, true, true))
        assertEquals(HistoryToggleAction.NONE, historyToggleAction(true, true, false, true))
        assertEquals(HistoryToggleAction.NONE, historyToggleAction(false, true, false, false))
    }
}
