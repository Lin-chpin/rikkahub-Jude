package me.rerere.rikkahub.ui.components.message

import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.images.ChatPhotoAspectRatioCache
import me.rerere.rikkahub.data.images.chatPhotoAspectRatio
import me.rerere.rikkahub.data.images.chatPhotoStackAspectRatio
import me.rerere.rikkahub.data.images.shouldCacheChatPhotoMimeType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPhotoLayoutTest {
    @Test
    fun calculatesLandscapePortraitAndSquareRatios() {
        assertEquals(1.5f, chatPhotoAspectRatio(1536, 1024)!!, 0f)
        assertEquals(2f / 3f, chatPhotoAspectRatio(1024, 1536)!!, 0f)
        assertEquals(1f, chatPhotoAspectRatio(800, 800)!!, 0f)
    }

    @Test
    fun rejectsInvalidDimensionsAndClampsExtremeImageRatios() {
        assertNull(chatPhotoAspectRatio(0, 800))
        assertNull(chatPhotoAspectRatio(800, 0))
        assertNull(chatPhotoAspectRatio(-1, 800))
        assertEquals(5f, chatPhotoAspectRatio(10_000, 1)!!, 0f)
        assertEquals(0.2f, chatPhotoAspectRatio(1, 10_000)!!, 0f)
    }

    @Test
    fun cachedBoundsCanBeRecordedAtImageSaveTime() {
        val url = "file:///chat-photo-layout-test.png"

        assertEquals(1.5f, ChatPhotoAspectRatioCache.record(url, 1536, 1024)!!, 0f)
        assertEquals(1.5f, ChatPhotoAspectRatioCache.cached(url)!!, 0f)
    }

    @Test
    fun onlyImageMimeTypesScheduleTheChatPhotoBoundsCache() {
        assertTrue(shouldCacheChatPhotoMimeType("image/jpeg"))
        assertTrue(shouldCacheChatPhotoMimeType("IMAGE/PNG"))
        assertFalse(shouldCacheChatPhotoMimeType("application/pdf"))
    }

    @Test
    fun keepsStackCardRatioInsideStablePortraitToSquareBounds() {
        assertEquals(0.75f, chatPhotoStackAspectRatio(0.2f), 0f)
        assertEquals(1.2f, chatPhotoStackAspectRatio(5f), 0f)
        assertEquals(0.9f, chatPhotoStackAspectRatio(Float.NaN), 0f)
    }

    @Test
    fun photoLayersKeepTheMainCardCenteredAndExposeBothSides() {
        assertEquals(listOf(1, 0), chatPhotoStackLayerOffsets(2))
        assertEquals(listOf(-1, 1, 0), chatPhotoStackLayerOffsets(3))
        assertEquals(listOf(-1, 2, 1, 0), chatPhotoStackLayerOffsets(4))
        assertEquals(listOf(-1, 2, 1, 0), chatPhotoStackLayerOffsets(5))
        assertEquals(1, chatPhotoStackLayers(4).count { it.relativeIndex == 0 })
        assertEquals(24.dp, chatPhotoStackSidePeek(3))
        assertEquals(34.dp, chatPhotoStackSidePeek(4))
        assertEquals(228.dp, chatPhotoStackCardWidth(296.dp, 34.dp))
    }

    @Test
    fun scaledLayersExposeTheRequestedVisiblePeek() {
        val expectedPeeks = mapOf(
            2 to mapOf(1 to 19f),
            3 to mapOf(-1 to 17f, 1 to 17f),
            4 to mapOf(-1 to 16f, 1 to 16f, 2 to 27f),
        )

        expectedPeeks.forEach { (count, peeks) ->
            val cardWidthPx = if (count == 4) 228f else 248f
            val layers = chatPhotoStackLayers(count).associateBy { it.relativeIndex }
            peeks.forEach { (relativeIndex, expectedPeek) ->
                val layer = layers.getValue(relativeIndex)
                val offset = chatPhotoStackLayerOffsetPx(
                    layer = layer,
                    cardWidthPx = cardWidthPx,
                    visiblePeekPx = expectedPeek,
                )
                val actualPeek = kotlin.math.abs(offset) - cardWidthPx * (1f - layer.scale) / 2f

                assertEquals(expectedPeek, actualPeek, 0.001f)
            }
        }
    }

    @Test
    fun incomingCardLandsExactlyAtTheRestingMainTransformForBothTwoPhotoDirections() {
        val layers = chatPhotoStackLayers(2)
        val incoming = layers.single { it.relativeIndex != 0 }
        val previous = chatPhotoLayerTransform(
            layer = incoming,
            imageCount = 2,
            incomingStep = -1,
            dragOffsetPx = 248f,
            cardWidthPx = 248f,
            visiblePeekPx = 19f,
        )
        val next = chatPhotoLayerTransform(
            layer = incoming,
            imageCount = 2,
            incomingStep = 1,
            dragOffsetPx = -248f,
            cardWidthPx = 248f,
            visiblePeekPx = 19f,
        )
        val restingMain = chatPhotoLayerTransform(
            layer = layers.single { it.relativeIndex == 0 },
            imageCount = 2,
            incomingStep = 1,
            dragOffsetPx = 0f,
            cardWidthPx = 248f,
            visiblePeekPx = 0f,
        )

        assertEquals(restingMain, previous)
        assertEquals(restingMain, next)
    }

    @Test
    fun interruptedSwipeCommitsItsPendingPhotoBeforeAnotherDrag() {
        assertEquals(0, chatPhotoIndexAfterPendingStep(activeIndex = 1, pendingStep = 1, imageCount = 2))
        assertEquals(2, chatPhotoIndexAfterPendingStep(activeIndex = 0, pendingStep = -1, imageCount = 3))
    }

    @Test
    fun interruptedSwipeResetsOnlyAfterOldResetAndMotionJobsFinish() = runBlocking {
        val events = mutableListOf<String>()
        val releaseReset = CompletableDeferred<Unit>()
        val previousReset = launch(start = CoroutineStart.UNDISPATCHED) {
            events += "previous_reset_started"
            releaseReset.await()
            events += "previous_reset_finished"
        }
        val interruptedRelease = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                events += "release_cancelled"
            }
        }
        val previousOffsetUpdate = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                events += "offset_update_cancelled"
            }
        }
        val resetOffset = launch(start = CoroutineStart.UNDISPATCHED) {
            resetChatPhotoStackOffsetAfterMotion(
                previousReset = previousReset,
                interruptedRelease = interruptedRelease,
                previousOffsetUpdate = previousOffsetUpdate,
            ) {
                events += "offset_reset"
            }
        }

        assertEquals(listOf("previous_reset_started"), events)
        releaseReset.complete(Unit)
        resetOffset.join()

        assertEquals(
            listOf(
                "previous_reset_started",
                "previous_reset_finished",
                "release_cancelled",
                "offset_update_cancelled",
                "offset_reset",
            ),
            events,
        )
    }
}
