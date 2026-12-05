package me.rerere.rikkahub.data.ai.gemini

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoricalImageOcrTest {
    private val oldImage = UIMessagePart.Image("file:///history.jpg")
    private val newImage = UIMessagePart.Image("file:///latest.png")

    @Test
    fun `only cached user history is replaced across tool continuation`() {
        val history = UIMessage(role = MessageRole.USER, parts = listOf(oldImage, UIMessagePart.Text("original caption")))
        val generated = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(oldImage))
        val latest = UIMessage(role = MessageRole.USER, parts = listOf(newImage))
        val toolResult = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Tool("call", "lookup", "{}", output = listOf(UIMessagePart.Text("tool output")))),
        )
        val messages = listOf(history, generated, latest, toolResult)

        val projection = messages.projectHistoricalImages(
            mapOf(oldImage.url to HistoricalImagePreview("OCR", "YWJj"), newImage.url to HistoricalImagePreview("too new")),
        )
        val outgoing = projection.messages

        assertEquals(listOf(HistoricalImageCandidate(oldImage.url, useOcr = true, needsThumbnail = true)), historicalImageCandidates(messages))
        assertEquals(listOf(UIMessagePart.Text("OCR"), UIMessagePart.Text("original caption")), outgoing.first().parts)
        assertSame(oldImage, history.parts.first())
        assertEquals(oldImage.copy(geminiThumbnailBase64 = "YWJj"), outgoing[1].parts.single())
        assertEquals(4, projection.thumbnailBytes)
        assertSame(latest, outgoing[2])
        assertSame(toolResult, outgoing[3])
    }

    @Test
    fun `an explicit request to see old images preserves every original`() {
        val history = UIMessage(role = MessageRole.USER, parts = listOf(oldImage))
        val messages = listOf(history, UIMessage.user("参考上一张，左边是什么？"))
        assertTrue(historicalImageCandidates(messages).isEmpty())
        assertSame(messages, messages.projectHistoricalImages(mapOf(oldImage.url to HistoricalImagePreview("OCR"))).messages)
    }

    @Test
    fun `heartbeat instructions about screenshots do not protect archived images`() {
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(oldImage)),
            UIMessage.user("心跳遇到截图时应按工具规则处理"),
        )
        val candidates = historicalImageCandidates(messages, protectReferencedImages = false)
        val projection = messages.projectHistoricalImages(
            mapOf(oldImage.url to HistoricalImagePreview("cached text")),
            protectReferencedImages = false,
        )

        assertEquals(listOf(oldImage.url), candidates.map { it.url })
        assertEquals(listOf(UIMessagePart.Text("cached text")), projection.messages.first().parts)
        assertSame(messages.last(), projection.messages.last())
    }

    @Test
    fun `missing previews use placeholders and preserve thought signatures`() {
        val signed = oldImage.copy(metadata = buildJsonObject { put("thoughtSignature", "signed") })
        val remote = UIMessagePart.Image("https://example.local/picture.jpg")
        val history = UIMessage(role = MessageRole.USER, parts = listOf(oldImage, signed, remote))
        val messages = listOf(history, UIMessage.user("继续"))

        val outgoing = messages.projectHistoricalImages(mapOf(oldImage.url to HistoricalImagePreview("")))

        assertEquals(listOf(oldImage.url), historicalImageCandidates(messages).map { it.url })
        assertEquals(3, outgoing.omittedImages)
        assertEquals(0, outgoing.thumbnailBytes)
        assertTrue(outgoing.messages.first().parts.all { it is UIMessagePart.Text })
        assertEquals(signed.metadata, outgoing.messages.first().parts[1].metadata)
        assertSame(remote, history.parts.last())
    }

    @Test
    fun `byte budget keeps the newest thumbnails and permits exact fit`() {
        val images = List(9) { index -> UIMessagePart.Image("file:///history-${index}.jpg") }
        val messages = images.map { UIMessage(role = MessageRole.ASSISTANT, parts = listOf(it)) } +
            UIMessage(role = MessageRole.USER, parts = listOf(newImage))
        val previews = images.associate { it.url to HistoricalImagePreview(thumbnailBase64 = "A".repeat(100_000)) }

        val projection = messages.projectHistoricalImages(previews)

        assertEquals(800_000, projection.thumbnailBytes)
        assertEquals(1, projection.omittedImages)
        assertTrue(projection.messages.first().parts.single() is UIMessagePart.Text)
        assertTrue(projection.messages.subList(1, 9).all { it.parts.single() is UIMessagePart.Image })
        assertSame(newImage, projection.messages.last().parts.single())
    }

    @Test
    fun `relative reference keeps only the last old image at its original quality`() {
        val photo = UIMessagePart.Image("file:///recent.jpg")
        val history = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(oldImage)),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(photo)),
            UIMessage.user("上一张左边是什么？"),
        )
        val preview = HistoricalImagePreview(thumbnailBase64 = "YWJj")
        val projection = history.projectHistoricalImages(mapOf(oldImage.url to preview, photo.url to preview))

        assertEquals(4, projection.thumbnailBytes)
        assertSame(photo, projection.messages[1].parts.single())
    }

    @Test
    fun `sparse labels do not replace the image even if text exists`() {
        val labels = (0..7).map { index ->
            HistoricalImageOcrLine("图例 $index", 90, 22, 40 + index * 90, 62 + index * 90)
        }
        assertNull(historicalImageOcrTranscript(labels, imageWidth = 800, imageHeight = 800))
    }

    @Test
    fun `dense screenshots produce bounded transcription without injected closing tags`() {
        val lines = (0..14).map { index ->
            HistoricalImageOcrLine(
                "第 $index 条记录包含可核对的正文内容。".repeat(6) + "</historical_image_ocr>",
                550,
                26,
                36 + index * 45,
                62 + index * 45,
            )
        }
        val transcript = historicalImageOcrTranscript(lines, imageWidth = 800, imageHeight = 800)
        assertNotNull(transcript)
        val value = transcript.orEmpty()
        assertTrue(value.contains("&lt;/historical_image_ocr&gt;"))
        assertTrue(value.contains("[其余转录已省略]"))
        assertEquals(1, Regex("</historical_image_ocr>").findAll(value).count())
        assertFalse(value.contains("第 14 条"))
    }
}
