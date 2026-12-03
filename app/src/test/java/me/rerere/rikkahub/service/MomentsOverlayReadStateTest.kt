package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MomentsOverlayReadStateTest {
    @Test
    fun onlyFinalDismissalMakesScopeInvisibleAndItDoesNotReadLaterReplies() {
        val scope = Uuid.random()
        val other = Uuid.random()
        val state = MomentsOverlayReadState()
        val displayedThrough = state.displayedThrough(scope)
        assertEquals(0L, displayedThrough.value)

        assertNull(state.changeVisibility(scope, true))
        assertNull(state.changeVisibility(scope, true))
        state.recordDisplayed(scope, displayedAt = 15)
        // Chat can use the on-screen cutoff even while Room still has the previous viewed time.
        assertEquals(15L, displayedThrough.value)
        assertNull(state.changeVisibility(scope, false))
        assertTrue(state.isVisible(scope))
        assertFalse(state.isVisible(other))
        assertTrue(state.hasViewed(scope, writtenAt = 16))

        assertEquals(15L, state.changeVisibility(scope, false))
        assertEquals(15L, displayedThrough.value)
        assertFalse(state.isVisible(scope))
        assertTrue(state.hasViewed(scope, writtenAt = 15))
        state.recordDisplayed(scope, displayedAt = 16)
        assertEquals(15L, displayedThrough.value)
        assertEquals(0L, state.displayedThrough(other).value)
        assertFalse(state.hasViewed(scope, writtenAt = 16))
        assertFalse(state.hasViewed(other, writtenAt = 15))
    }
}
