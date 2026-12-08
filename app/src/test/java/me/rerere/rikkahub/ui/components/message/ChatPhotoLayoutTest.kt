package me.rerere.rikkahub.ui.components.message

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
        assertEquals(listOf(-1, 1, 2, 0), chatPhotoStackLayerOffsets(4))
        assertEquals(listOf(-2, 2, -1, 1, 0), chatPhotoStackLayerOffsets(5))
        assertEquals(listOf(-22, 22, 0, 0), chatPhotoStackVisibleOffsets(4))
        assertEquals(listOf(-36, 36, -22, 22, 0), chatPhotoStackVisibleOffsets(5))
    }
}
