package me.rerere.rikkahub.data.voice

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class VoicePaceProjectionTest {
    @Test
    fun keepExamplesAndUserInput() {
        val example = "解释 [pace:slow] 的意义\n```\n[pace:fast] example\n```\n[pace:slow](url)"
        val raw = "[pace:fast] 你好\n（speed：0.80）慢些\n" + example
        val message = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(raw)))
        assertSame(message, message.withoutLeakedVoicePace(history = true))
        val assistant = message.copy(role = MessageRole.ASSISTANT)
        val clean = assistant.withoutLeakedVoicePace()
        assertEquals("你好\n慢些\n" + example, (clean.parts.single() as UIMessagePart.Text).text)
        assertSame(clean, clean.withoutLeakedVoicePace())
        assertEquals("慢。快！", "[pace:slow]慢。[pace:fast]快！".withoutLeakedVoicePace())
    }

    @Test
    fun handleSentenceSpacingWithoutTouchingInlineCodeOrLinks() {
        val raw = "慢。 [pace:fast]快！ `Hello. [pace:slow] code` Hello. [speed:1.12] Hurry! [pace:fast](url)"
        val expected = "慢。 快！ `Hello. [pace:slow] code` Hello. Hurry! [pace:fast](url)"
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(raw)))
        for (history in listOf(false, true)) {
            assertEquals(expected, (message.withoutLeakedVoicePace(history).parts.single() as UIMessagePart.Text).text)
        }
    }

    @Test
    fun cleanOnlyExecutedVoiceToolOnRequestCopy() {
        val raw = """{"segments":[{"type":"voice","text":"[pace:slow] hi","pace":"fast"}]}"""
        val pending = UIMessagePart.Tool("id", CHAT_VOICE_REPLY_TOOL_NAME, raw)
        val done = pending.copy(output = listOf(UIMessagePart.Text("ok")))
        val other = done.copy(toolName = "other")
        val original = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pending, done, other))
        assertSame(original, original.withoutLeakedVoicePace())
        val history = original.withoutLeakedVoicePace(history = true)
        assertSame(pending, history.parts[0])
        assertSame(other, history.parts[2])
        assertEquals("""{"segments":[{"type":"voice","text":"hi"}]}""", (history.parts[1] as UIMessagePart.Tool).input)
        assertEquals(raw, done.input)
    }
}
