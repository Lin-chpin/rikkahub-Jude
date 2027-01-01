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

    @Test fun expandingStartsAtTheNewestPageAndAPinnedTargetLoadsItsNeighbors() {
        val order = List(240) { Uuid.random() }
        assertEquals(order.takeLast(64), order.historyPage(null))
        assertEquals(order.subList(48, 112), order.historyPage(order[80]))
        assertEquals(order.take(32), order.historyPage(order.first()))
        assertTrue(order.historyPage(Uuid.random()).isEmpty())
    }

    @Test fun prefetchLoadsOnlyInTheRequestedDirection() {
        val order = List(240) { Uuid.random() }
        assertEquals(order.subList(17, 81), order.historyPage(order[80], -1))
        assertEquals(order.subList(81, 145), order.historyPage(order[81], 1))
        assertEquals(order.takeLast(1), order.historyPage(order.last(), 1))
    }
}
