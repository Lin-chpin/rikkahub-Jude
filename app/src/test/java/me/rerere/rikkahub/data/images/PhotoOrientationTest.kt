package me.rerere.rikkahub.data.images

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoOrientationTest {
    @Test fun cacheAndPixelTransformsAgreeOnExifOrientation() {
        for (exif in 1..8) {
            val (width, height) = orientedSize(400, 300, exif)
            val (degrees, mirror) = orientationTransform(exif)
            assertEquals(if (exif in 5..8) .75f else 4f / 3, chatPhotoAspectRatio(width, height))
            assertEquals(listOf(0, 0, 180, 180, 90, 90, 270, 270)[exif - 1], degrees)
            assertEquals(exif in listOf(2, 4, 5, 7), mirror)
        }
    }
}
