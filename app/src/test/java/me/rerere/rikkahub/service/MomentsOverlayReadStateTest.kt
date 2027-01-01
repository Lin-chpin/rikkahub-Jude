package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MomentsOverlayReadStateTest {
    @Test
    fun closingBeforeDisplayDeliversOnlyUnseenInteractionsOnce() {
        val scope = Uuid.random()
        val state = MomentsOverlayReadState()
        val like = MomentsInteraction(scope, null, "test", MomentsInteractionType.LIKED, 12)
        val reply = like.copy(type = MomentsInteractionType.REPLIED_TO_COMMENT, occurredAt = 13)
        state.changeVisibility(scope, true)
        state.changeVisibility(scope, true)
        assertFalse(state.notifyOrDefer(like))
        assertFalse(state.notifyOrDefer(reply))
        state.recordDisplayed(scope, 12)
        state.changeVisibility(scope, false)
        assertTrue(state.takeUndisplayed(scope).isEmpty())
        state.changeVisibility(scope, false)
        assertEquals(listOf(reply), state.takeUndisplayed(scope).filter(state::notifyOrDefer))
        assertTrue(state.takeUndisplayed(scope).isEmpty())
        assertFalse(state.notifyOrDefer(like))
        assertTrue(state.notifyOrDefer(reply.copy(occurredAt = 15)))
    }

    @Test
    fun likeBeforeFirstRenderSurvivesCloseAndReopen() {
        val state = MomentsOverlayReadState()
        val scope = Uuid.random()
        val like = MomentsInteraction(scope, null, "test", MomentsInteractionType.LIKED, 12)
        state.changeVisibility(scope, true)
        assertFalse(state.notifyOrDefer(like))
        assertTrue(state.notifyOrDefer(like.copy(scopeId = Uuid.random())))
        assertNull(state.changeVisibility(scope, false))
        val pending = state.takeUndisplayed(scope)
        assertEquals(listOf(like), pending)
        state.changeVisibility(scope, true)
        assertTrue(pending.filter(state::notifyOrDefer).isEmpty())
        state.recordDisplayed(scope, 12)
        state.changeVisibility(scope, false)
        assertTrue(state.takeUndisplayed(scope).isEmpty())
    }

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
