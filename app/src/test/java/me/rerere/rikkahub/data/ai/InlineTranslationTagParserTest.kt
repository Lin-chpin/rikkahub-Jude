package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class InlineTranslationTagParserTest {
    @Test fun multiBubblePromptRequestsOnlyForeignParagraphsInOrder() {
        val multi = requireNotNull(inlineTranslationPrompt("Normal", true))
        assertTrue("只翻译含外文的段落" in multi && "不复述纯中文段落" in multi)
        assertTrue("按正文出现顺序逐段" in multi && "译文之间留一个空行" in multi)
        assertTrue(listOf("编号", "计数", "段号", "[17]").none { it in multi })
    }

    @Test fun wholeReplyKeepsChineseParagraphsAndVoiceCallsSkipTranslationPrompt() {
        val single = requireNotNull(inlineTranslationPrompt("Normal", false))
        assertTrue("中文段落原样保留" in single && "编号" !in single)
        assertEquals(null, inlineTranslationPrompt("VoiceCall", true))
    }

    @Test
    fun keepsOriginalParagraphNumbersInTheAnnotationOnly() {
        val source = "中文\n\nHello\n\n中文\n\nBye"
        val numbered = "[2] 你好\n\n[4] 再见"
        val result = UIMessage.assistant("$source\n<zh_trans>$numbered</zh_trans>").extractInlineTranslation()
        assertEquals(source, result.toText())
        assertEquals(listOf(UIMessageAnnotation.InlineTranslation(numbered)), result.annotations)
    }

    @Test
    fun allPartialSuffixesStayHiddenUntilClosed() {
        val block = "<zh_trans>你好</zh_trans>"
        for (length in 1 until block.length) {
            val message = UIMessage.assistant("Hello\n" + block.take(length)).extractInlineTranslation()
            assertEquals("Hello", message.toText())
            assertTrue(message.annotations.isEmpty())
        }
    }

    @Test
    fun joinsProviderPartsWithoutDroppingOtherAnnotationsOrAttachments() {
        val audio = UIMessagePart.Audio("file:///clip.wav")
        val citation = UIMessageAnnotation.UrlCitation("Title", "https://example.org")
        val result = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("Hello\n<zh_"), audio, UIMessagePart.Text("trans> 你好 </zh_trans>\n")),
            annotations = listOf(citation),
        ).extractInlineTranslation()
        assertSame(audio, result.parts[1])
        assertEquals(listOf("Hello", ""), result.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        val translation = UIMessageAnnotation.InlineTranslation("你好")
        assertEquals(listOf(citation, translation), result.annotations)
        val serializer = UIMessageAnnotation.serializer()
        assertEquals(translation, Json.decodeFromString(serializer, Json.encodeToString(serializer, translation)))
    }

    @Test
    fun leavesChineseUserTextAndQuotedExamplesAlone() {
        val chinese = UIMessage.assistant("你好，今天怎么样？")
        val user = UIMessage.user("Hello<zh_trans>你好</zh_trans>")
        val example = UIMessage.assistant("Example: <zh_trans>translation</zh_trans> inside a sentence")
        val literal = UIMessage.assistant("输出 `<zh_trans>` 标签。")
        for (message in listOf(chinese, user, example, literal)) assertSame(message, message.extractInlineTranslation())
    }
}
