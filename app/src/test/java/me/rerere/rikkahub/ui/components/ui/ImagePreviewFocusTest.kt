package me.rerere.rikkahub.ui.components.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ImagePreviewFocusTest {
    @Test
    fun retainsTheSameImageAfterInsertionOrRemovalBeforeIt() {
        assertEquals(2, imagePreviewFocusIndex(listOf("inserted", "first", "viewed"), "viewed", 1))
        assertEquals(0, imagePreviewFocusIndex(listOf("viewed", "last"), "viewed", 1))
    }

    @Test
    fun selectsTheAdjacentImageWhenTheViewedImageIsRemoved() {
        assertEquals(1, imagePreviewFocusIndex(listOf("first", "next"), "removed", 1))
        assertEquals(0, imagePreviewFocusIndex(listOf("first"), "removed", 1))
    }

    @Test
    fun retainsTheIndexForARepeatedUrlFromExistingCallers() {
        assertEquals(1, imagePreviewFocusIndex(listOf("same-url", "same-url"), "same-url", 1))
    }
}
