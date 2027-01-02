package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.extractInlineTranslation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InlineTranslationSegmentsTest {
    private fun align(source: String, translation: String) = alignInlineTranslation(
        mapOf((0 to 0) to source.splitAssistantTextSegments()), translation,
    )

    @Test
    fun singleForeignBubbleSurroundedByChineseKeepsItsIndexWithOrWithoutCopiedTail() {
        val source = (1..22).joinToString("\n\n") { if (it == 17) "Hello" else "中文 $it" }
        val tail = (18..22).joinToString("\n\n") { "中文 $it" }
        for (translation in listOf("你好", "[17] 你好", "你好\n\n$tail", source.replace("Hello", "你好"))) {
            assertEquals(mapOf((0 to 0) to mapOf(16 to "你好")), align(source, translation))
        }
    }

    @Test
    fun numbersCanBeSparseOrOutOfOrderAcrossRuns() {
        val plans = mapOf(
            (0 to 0) to "纯中文\n\nHello".splitAssistantTextSegments(),
            (2 to 0) to "中文\n\nまたね".splitAssistantTextSegments(),
        )
        val expected = mapOf((0 to 0) to mapOf(1 to "你好"), (2 to 0) to mapOf(1 to "再见"))
        assertEquals(expected, alignInlineTranslation(plans, "[4] 再见\n[2] 你好"))
        assertEquals(expected, alignInlineTranslation(plans, "你好\n\n再见"))
        assertEquals(mapOf((2 to 0) to mapOf(1 to "再见")), alignInlineTranslation(plans, "[4] 再见"))
    }

    @Test
    fun unchangedAndPureChineseParagraphsNeverGetSwitches() {
        assertTrue(align("原文\n\n中文", "改写\n\n译文")!!.isEmpty())
        assertNull(align("Hello\n\n中文", "Hello\n\n改写"))
        assertEquals(mapOf(1 to "改写"), align("中文\n\nHello", "[1] 改写")?.get(0 to 0))
        assertEquals(mapOf((0 to 0) to mapOf(0 to "你好")), align("Hello", "你好"))
    }

    @Test
    fun unresolvableIndicesAndAmbiguousTailsKeepTranslationSeparate() {
        for (translation in listOf("[0] 零", "[3] 越界", "[2]")) {
            assertNull(align("Hello\n\nBye", translation))
        }
        assertNull(align("前面\n\nHello\n\n结尾", "你好\n\n不匹配"))
    }

    @Test
    fun wrongStoredNumberOnChineseTailRecoversTheLatinBubble() {
        val source = (1..16).joinToString("\n\n") { if (it == 14) "Ne timeas, quia ego tecum sum." else "中文 $it" }
        val expected = mapOf((0 to 0) to mapOf(13 to "“不要害怕，因为我与你同在。”"))
        assertEquals(expected, align(source, "[16] “不要害怕，因为我与你同在。”"))
    }

    @Test
    fun preferSentencesButAllowTranslatedShortWords() {
        val prefix = "这里提到 MCP\n\n这里使用 AI\n\n确认是 OK\n\n网址 https://example.org/path\n\n代码 `good morning`"
        val source = "$prefix\n\nNe timeas"
        assertEquals(mapOf(5 to "不要害怕"), align(source, "不要害怕")?.get(0 to 0))
        assertEquals(mapOf(0 to "协议", 1 to "智能", 2 to "好的", 5 to "不要害怕"),
            align(source, "协议\n\n智能\n\n好的\n\n不要害怕")?.get(0 to 0))
        assertTrue(align("中文 `Hello`\n\nhttps://example.org", "误译")!!.isEmpty())
        for (mixed in listOf("这里说的是 good morning", "这里说的是 また", "这里说的是 Пр", "你好Hello")) {
            assertEquals(mapOf(1 to "问候"), align("提到了 AI\n\n$mixed", "问候")?.get(0 to 0))
        }
    }

    @Test
    fun invalidNumbersRetryInOrderAndFallbackOnlyRemovesLinePrefixes() {
        val expected = mapOf(0 to "一", 1 to "二")
        for (value in listOf("[1] 一\n[1] 二", "[12] 一\n\n[0] 二", "[2] 一\n[999999999999] 二")) {
            assertEquals(expected, align("Hello\n\nBye", value)?.get(0 to 0))
        }
        val merged = "[16] **你好** [2] 再见"
        assertNull(align("Hello\n\nBye", merged))
        assertEquals("**你好** [2] 再见", formatFallbackInlineTranslation(merged))
        assertEquals("一\n\n二", formatFallbackInlineTranslation("[2] 一\n\n [5] 二"))
        assertNull(align("Hello", "[1] Hello"))
    }

    @Test
    fun overflowRunsOnlyOfferFallbackWhenThereIsForeignText() {
        val label = "[表情:开心]"
        val stickers = List(40) { UIMessageAnnotation.Sticker("$it", "file:///$it.png", label, "msg", it) }
        fun layout(last: String): AssistantBubbleLayout {
            val blocks = listOf(UIMessagePart.Text(("中文" + label).repeat(40) + last)).groupMessageParts()
            return planAssistantBubbleLayout(blocks, projectStickers(blocks, stickers))
        }
        val chinese = layout("结尾")
        assertEquals(listOf("结尾"), chinese.overflow.values.toList())
        assertTrue(alignInlineTranslation(chinese, "误译")!!.isEmpty())
        assertNull(alignInlineTranslation(layout("Bye"), "再见"))
    }

    @Test
    fun cappedBubbleCannotReplaceEmbeddedCodeOrChineseText() {
        val segments = "前言\n\nHello\n\n~~~\ncode\n~~~\n\n结尾".splitAssistantTextSegments(2)
        assertNull(alignInlineTranslation(mapOf((0 to 0) to segments), "你好"))
        assertTrue(align("中文\n\n~~~\nHello\n~~~", "误译")!!.isEmpty())
    }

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
