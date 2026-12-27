package me.rerere.ai.util

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageFileEncoderTest {
    @Test
    fun callFrameReturnsOnlyJpegPayloadForGeminiAndClaude() {
        val frame = UIMessagePart.Image("data:image/jpeg;base64,/9j/2Q==")
        assertEquals(EncodedImage("/9j/2Q==", "image/jpeg"), frame.encodeBase64(withPrefix = false).getOrThrow())
    }

    @Test
    fun openAiKeepsTheCompletePngUri() {
        val uri = "data:image/png;base64,iVBORw0KGgo="
        val image = UIMessagePart.Image(uri)
        assertEquals(EncodedImage(uri, "image/png"), image.encodeBase64(withPrefix = true).getOrThrow())
        assertEquals(uri, image.encodeBase64().getOrThrow().base64)
    }

    @Test
    fun normalizesOnlyTheMimeTypeAndDefaultsToJpeg() {
        val uri = "DATA:IMAGE/JPEG;BASE64,aBcD"
        val expected = EncodedImage("aBcD", "image/jpeg")
        for (input in listOf(uri, "data:;base64,aBcD", "Data:Image/Jpeg;charset=utf-8;Base64,aBcD")) {
            assertEquals(expected, UIMessagePart.Image(input).encodeBase64(false).getOrThrow())
        }
        assertEquals(EncodedImage(uri, "image/jpeg"), UIMessagePart.Image(uri).encodeBase64().getOrThrow())
    }

    @Test
    fun rejectsMissingMarkerOrEmptyPayloadWhenRawBase64IsRequired() {
        for (uri in listOf("data:image/jpeg,abc", "data:image/jpeg;base64", "data:image/jpeg;base64,",
            "data:image/jpeg;base64,   ", "data:image/jpeg,abc;base64,xyz")) {
            val result = UIMessagePart.Image(uri).encodeBase64(withPrefix = false)
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        }
    }
}
