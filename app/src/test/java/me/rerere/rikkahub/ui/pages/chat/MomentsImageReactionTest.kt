package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.service.MomentsImageReaction
import me.rerere.rikkahub.service.MomentsImageReactionResolution
import me.rerere.rikkahub.service.MomentsOcrAttempt
import me.rerere.rikkahub.service.MomentsReactionAttempt
import me.rerere.rikkahub.service.extractJsonObject
import me.rerere.rikkahub.service.resolveMomentsImageReaction
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsImageReactionTest {
    @Test
    fun `direct vision exception falls back to OCR and preserves OCR description`() = runBlocking {
        var ocrCalled = false
        var textReactionCalled = false
        var textDescription: String? = null

        val result = resolveMomentsImageReaction(
            directVisionSupported = true,
            ocrConfigured = true,
            directVisionAttempt = { throw IllegalStateException("vision request failed") },
            runOcr = {
                ocrCalled = true
                MomentsOcrAttempt.Success("A red bicycle beside a tree")
            },
            textReaction = { description ->
                textReactionCalled = true
                textDescription = description
                MomentsReactionAttempt.Ready(MomentsImageReaction(liked = true, comment = "Nice ride"))
            },
        )

        assertEquals(
            MomentsImageReactionResolution.Ready(
                MomentsImageReaction(
                    liked = true,
                    comment = "Nice ride",
                    imageDescription = "A red bicycle beside a tree",
                )
            ),
            result,
        )
        assertTrue(ocrCalled)
        assertTrue(textReactionCalled)
        assertEquals("A red bicycle beside a tree", textDescription)
    }

    @Test
    fun `direct vision failure without OCR configuration reports explicit setup issue`() = runBlocking {
        var ocrCalled = false

        val result = resolveMomentsImageReaction(
            directVisionSupported = true,
            ocrConfigured = false,
            directVisionAttempt = { MomentsReactionAttempt.InvalidResponse },
            runOcr = {
                ocrCalled = true
                MomentsOcrAttempt.Success("unused")
            },
            textReaction = { error("text reaction must not run") },
        )

        assertEquals(MomentsImageReactionResolution.OcrNotConfiguredAfterVisionFailure, result)
        assertFalse(ocrCalled)
    }

    @Test
    fun `direct vision failure with OCR failure reports OCR detail without calling chat model`() = runBlocking {
        var textReactionCalled = false

        val result = resolveMomentsImageReaction(
            directVisionSupported = true,
            ocrConfigured = true,
            directVisionAttempt = { MomentsReactionAttempt.EmptyText },
            runOcr = { MomentsOcrAttempt.Failed("OCR request failed: HTTP 503") },
            textReaction = {
                textReactionCalled = true
                MomentsReactionAttempt.Ready(MomentsImageReaction(liked = false, comment = ""))
            },
        )

        assertEquals(MomentsImageReactionResolution.OcrFailed("OCR request failed: HTTP 503"), result)
        assertFalse(textReactionCalled)
    }

    @Test
    fun `JSON extraction ignores braces in image description and surrounding prose`() {
        val response = """
            Some prose with {unbalanced braces and a harmless {sample}.
            [image_desc]A box {with nested {braces}}[/image_desc]
            {"like":true,"comment":"A room with {blue} walls"}
            [image_desc]Another {description}[/image_desc]
        """.trimIndent()

        assertEquals(
            "{\"like\":true,\"comment\":\"A room with {blue} walls\"}",
            response.extractJsonObject(),
        )
    }
}