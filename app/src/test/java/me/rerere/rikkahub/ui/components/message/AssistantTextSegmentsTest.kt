package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantTextSegmentsTest {
    @Test
    fun stickersPreserveParagraphOrderAndShareTheMessageLimit() {
        val label = "[表情:开心]"
        val before = (1..39).joinToString("\n\n") { "第$it 段" }
        val after = "后续一\n\n后续二"
        val blocks = listOf(UIMessagePart.Text(before + label + after)).groupMessageParts()
        val sticker = UIMessageAnnotation.Sticker("id", "file:///face.png", label, "message", 0)
        val projected = projectStickers(blocks, listOf(sticker))
        val plans = planAssistantBubbles(blocks, projected)
        assertEquals(setOf(0 to 0, 0 to 2), plans.keys)
        assertEquals(before.splitAssistantTextSegments(), plans.getValue(0 to 0))
        assertEquals(listOf(AssistantTextSegment.Paragraph(after)), plans.getValue(0 to 2))
        assertEquals(40, plans.values.sumOf { it.size })
    }

    @Test
    fun longIntroductionReservesBubblesAfterEachSticker() {
        val label = "[表情:开心]"
        val intro = (1..40).joinToString("\n\n") { "段落$it" }
        val blocks = listOf(UIMessagePart.Text("$intro${label}中间${label}最后")).groupMessageParts()
        val stickers = List(2) { UIMessageAnnotation.Sticker("$it", "file:///$it.png", label, "msg", it) }
        val plans = planAssistantBubbles(blocks, projectStickers(blocks, stickers))
        assertEquals(40, plans.values.sumOf { it.size })
        assertEquals(intro.splitAssistantTextSegments(38), plans.getValue(0 to 0))
        assertEquals(listOf(AssistantTextSegment.Paragraph("中间")), plans.getValue(0 to 2))
        assertEquals(listOf(AssistantTextSegment.Paragraph("最后")), plans.getValue(0 to 4))
    }

    @Test
    fun normalTenParagraphsAndExactlyFortyRemainSeparate() {
        for (count in listOf(10, 40)) {
            val paragraphs = (1..count).map { "Paragraph $it" }
            val result = paragraphs.joinToString("\n\n").splitAssistantTextSegments(maxSegments = 40)
            assertEquals(paragraphs.map { AssistantTextSegment.Paragraph(it) }, result)
        }
    }

    @Test
    fun caps1167ParagraphsWithoutLosingText() {
        val paragraphs = (1..1167).map { "Paragraph $it" }
        val result = paragraphs.joinToString("\n\n").splitAssistantTextSegments(maxSegments = 40)
        assertEquals(40, result.size)
        assertTrue(result.all { it is AssistantTextSegment.Paragraph })
        assertEquals(paragraphs.joinToString("\n\n"), result.joinToString("\n\n") {
            (it as AssistantTextSegment.Paragraph).text
        })
    }

    @Test
    fun overflowPreservesRawMarkdownAcrossCrLfAndATildeFence() {
        val intro = (1..39).joinToString("\r\n\r\n") { "Paragraph $it" }
        val suffix = "~~~kotlin\r\n  print(1)\r\n\r\n  print(2)\r\n~~~\r\n\r\n---\r\n\r\nTail  "
        val result = "$intro\r\n\r\n$suffix".splitAssistantTextSegments(maxSegments = 40)
        assertEquals(40, result.size)
        assertEquals(AssistantTextSegment.Paragraph(suffix), result.last())
    }

    @Test
    fun adjacentTextPartsShareTheCapAndLeaveAttachmentsInOrder() {
        val first = (1..25).joinToString("\n\n") { "Paragraph $it" }
        val second = (26..50).joinToString("\n\n") { "Paragraph $it" }
        val image = UIMessagePart.Image("file:///image")
        val trailingText = UIMessagePart.Text("After image")
        val merged = listOf(UIMessagePart.Text(first), UIMessagePart.Text(second), image, trailingText)
            .combineAdjacentAssistantTextParts()
        assertEquals(listOf(image, trailingText), merged.drop(1))
        val combined = (merged.first() as UIMessagePart.Text).text
        val bubbles = combined.splitAssistantTextSegments(maxSegments = 40)
        assertEquals(40, bubbles.size)
        assertEquals(combined, bubbles.joinToString("\n\n") { (it as AssistantTextSegment.Paragraph).text })
    }
}
