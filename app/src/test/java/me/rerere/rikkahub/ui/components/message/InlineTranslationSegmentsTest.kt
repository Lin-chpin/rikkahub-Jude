package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.extractInlineTranslation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InlineTranslationSegmentsTest {
    @Test
    fun parsedTranslationFollowsParagraphsAcrossStickersAndMarkdown() {
        val label = "[表情:开心]"
        val source = "**Hello**\n\n---\n\nSecond\n\n~~~\n42\n~~~\n\n" + label + "Bye"
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("$source<zh_trans>**你好**\r\n\r\n第二段\n\n再见</zh_trans>")),
            annotations = listOf(UIMessageAnnotation.Sticker("id", "file:///face.png", label, "msg", 0)),
        ).extractInlineTranslation()
        val translation = message.annotations.filterIsInstance<UIMessageAnnotation.InlineTranslation>().single().text
        val blocks = message.parts.groupMessageParts()
        val plans = planAssistantBubbles(blocks, projectStickers(blocks, message.annotations))
        assertEquals(
            mapOf((0 to 0) to mapOf(0 to "**你好**", 2 to "第二段"), (0 to 2) to mapOf(0 to "再见")),
            alignInlineTranslation(plans, translation),
        )
    }

    @Test
    fun identicalParagraphsKeepSeparateIndices() {
        val plans = mapOf((0 to 0) to "Hi\n\nHi".splitAssistantTextSegments())
        assertEquals(
            mapOf(0 to "你好", 1 to "你好"),
            alignInlineTranslation(plans, "你好\n\n你好")?.get(0 to 0),
        )
    }

    @Test
    fun wholeBubbleAndMismatchedParagraphsUseTheEntireTranslation() {
        val plans = mapOf((0 to 0) to "One\n\nTwo".splitAssistantTextSegments())
        assertNull(alignInlineTranslation(emptyMap(), "一\n\n二"))
        assertNull(alignInlineTranslation(plans, "一和二"))
        assertNull(alignInlineTranslation(plans, "一\n\n二\n\n三"))
        assertNull(alignInlineTranslation(plans, null))
    }
}
