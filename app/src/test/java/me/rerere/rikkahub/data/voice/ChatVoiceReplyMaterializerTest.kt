package me.rerere.rikkahub.data.voice

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.InlineAudioTranscript
import me.rerere.rikkahub.data.ai.notifyDirectAudioRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatVoiceReplyMaterializerTest {
    @Test
    fun savesOnlyToCurrentDirectAudioAndCleansDraftAndFallback() {
        val url = "file:///current.wav"
        val user = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Audio(url)))
        val tool = UIMessagePart.Tool(
            toolCallId = "reply",
            toolName = CHAT_VOICE_REPLY_TOOL_NAME,
            input = """{"segments":[
                {"type":"text","text":"<voice_transcript>听感：温和</voice_transcript>"},
                {"type":"voice","text":"Hello<voice_transcript>原话：早上好</voice_transcript>","translation":"你好"}
            ]}""",
            output = listOf(UIMessagePart.Text(CHAT_VOICE_REPLY_TOOL_RESULT_PROMPT)),
        )
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))
        val saved = mutableListOf<Pair<String, String>>()
        var cache: InlineAudioTranscript? = null
        notifyDirectAudioRequest(listOf(user), url) { direct ->
            cache = direct?.let { InlineAudioTranscript("Normal") { text -> saved += it to text } }
        }
        val write = requireNotNull(cache)::saveIfChanged
        assertEquals("Hello", reply.chatVoiceReplyDraft()?.plainText)
        assertNull(findChatVoiceReplyMaterializationTarget(listOf(user, reply), setOf(user.id, reply.id), write))
        assertEquals(0, saved.size)
        val target = requireNotNull(findChatVoiceReplyMaterializationTarget(listOf(user, reply), setOf(user.id), write))
        assertEquals(listOf(url to "听感：温和\n原话：早上好"), saved)
        assertEquals("你好", target.parsedReply.segments.single().translation)
        assertEquals("Hello", reply.withChatVoiceReplyPlainText(target.parsedReply).toText().trim())
    }
}
