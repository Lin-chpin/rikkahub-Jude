package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.model.BackgroundCropTransform
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundCropTransformTest {
    @Test
    fun defaultTransformKeepsTheCenteredCropAtAnyViewportSize() {
        val translation = backgroundCropTranslation(
            transform = BackgroundCropTransform(),
            viewportWidth = 400f,
            viewportHeight = 800f,
        )

        assertEquals(0f, translation.x, 0f)
        assertEquals(0f, translation.y, 0f)
    }

    @Test
    fun normalizedPanMovesByTheSameFractionOfCropOverflowForDifferentViewports() {
        val transform = BackgroundCropTransform(
            zoom = 2f,
            horizontalOffset = 0.5f,
            verticalOffset = -1f,
        )

        val phone = backgroundCropTranslation(transform, 400f, 800f)
        val tablet = backgroundCropTranslation(transform, 800f, 1200f)

        assertEquals(100f, phone.x, 0f)
        assertEquals(-400f, phone.y, 0f)
        assertEquals(200f, tablet.x, 0f)
        assertEquals(-600f, tablet.y, 0f)
    }

    @Test
    fun outOfRangeValuesAreClampedBeforeComputingTranslation() {
        val translation = backgroundCropTranslation(
            transform = BackgroundCropTransform(
                zoom = 10f,
                horizontalOffset = -3f,
                verticalOffset = 2f,
            ),
            viewportWidth = 100f,
            viewportHeight = 200f,
        )

        assertEquals(-150f, translation.x, 0f)
        assertEquals(300f, translation.y, 0f)
    }

    @Test
    fun dragMovesTheImageWithinTheFixedScreenFrame() {
        val transform = backgroundCropAfterGesture(
            transform = BackgroundCropTransform(zoom = 2f),
            panX = 100f,
            panY = -200f,
            zoomChange = 1f,
            centroidX = 200f,
            centroidY = 400f,
            viewportWidth = 400f,
            viewportHeight = 800f,
        )

        val translation = backgroundCropTranslation(transform, 400f, 800f)
        assertEquals(100f, translation.x, 0f)
        assertEquals(-200f, translation.y, 0f)
    }

    @Test
    fun dragAtDefaultZoomUsesTheImageOverflowInsideTheFixedFrame() {
        val wideImage = backgroundCropAfterGesture(
            transform = BackgroundCropTransform(),
            panX = 100f,
            panY = 80f,
            zoomChange = 1f,
            centroidX = 200f,
            centroidY = 400f,
            viewportWidth = 400f,
            viewportHeight = 800f,
            imageAspectRatio = 16f / 9f,
        )
        val wideTranslation = backgroundCropTranslation(wideImage, 400f, 800f, imageAspectRatio = 16f / 9f)

        assertEquals(100f, wideTranslation.x, 0.001f)
        assertEquals(0f, wideTranslation.y, 0f)

        val tallImage = backgroundCropAfterGesture(
            transform = BackgroundCropTransform(),
            panX = 60f,
            panY = -100f,
            zoomChange = 1f,
            centroidX = 200f,
            centroidY = 400f,
            viewportWidth = 400f,
            viewportHeight = 800f,
            imageAspectRatio = 0.25f,
        )
        val tallTranslation = backgroundCropTranslation(tallImage, 400f, 800f, imageAspectRatio = 0.25f)

        assertEquals(0f, tallTranslation.x, 0f)
        assertEquals(-100f, tallTranslation.y, 0.001f)
    }

    @Test
    fun pinchZoomKeepsTheChosenPointAnchoredAndStaysWithinLimits() {
        val transform = backgroundCropAfterGesture(
            transform = BackgroundCropTransform(),
            panX = 0f,
            panY = 0f,
            zoomChange = 10f,
            centroidX = 100f,
            centroidY = 200f,
            viewportWidth = 400f,
            viewportHeight = 800f,
        )

        assertEquals(4f, transform.zoom, 0f)
        val translation = backgroundCropTranslation(transform, 400f, 800f)
        assertEquals(300f, translation.x, 0.001f)
        assertEquals(600f, translation.y, 0.001f)
    }

    @Test
    fun chatAndVoiceCallUseTheirOwnSavedCropTransforms() {
        val chatCrop = BackgroundCropTransform(zoom = 1.5f, horizontalOffset = -0.4f)
        val callCrop = BackgroundCropTransform(zoom = 3f, verticalOffset = 0.8f)
        val assistant = Assistant(
            backgroundCrop = chatCrop,
            voiceCallBackgroundCrop = callCrop,
        )

        assertEquals(chatCrop, assistant.backgroundCropFor(useVoiceCallBackground = false))
        assertEquals(callCrop, assistant.backgroundCropFor(useVoiceCallBackground = true))
    }
}
