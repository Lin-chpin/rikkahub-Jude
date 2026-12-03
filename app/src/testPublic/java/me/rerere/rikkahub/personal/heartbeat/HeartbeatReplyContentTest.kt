package me.rerere.rikkahub.personal.heartbeat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ChatVoiceAudioSegment
import me.rerere.ai.ui.ChatVoiceReplySegment
import me.rerere.ai.ui.ChatVoiceReplySegmentType
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.voice.CHAT_VOICE_REPLY_TOOL_NAME
import me.rerere.rikkahub.data.voice.CHAT_VOICE_REPLY_TOOL_RESULT_PROMPT
import me.rerere.rikkahub.data.voice.chatVoiceReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatReplyContentTest {
    private val spokenText = "我来和你说声晚安。"
    private val voiceTool = UIMessagePart.Tool(
        toolCallId = "heartbeat-voice",
        toolName = CHAT_VOICE_REPLY_TOOL_NAME,
        input = """{"segments":[{"type":"voice","text":"$spokenText"}]}""",
        output = listOf(UIMessagePart.Text(CHAT_VOICE_REPLY_TOOL_RESULT_PROMPT)),
    )
    private val voiceOnly = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(voiceTool))

    @Test
    fun usesExecutedVoiceOnlyTranscriptAsHeartbeatText() {
        val content = resolveHeartbeatReplyContent(voiceOnly, listOf(voiceOnly), allowVoice = true)

        assertEquals("", voiceOnly.toText())
        assertEquals(spokenText, content.text)
        assertNotNull(content.voiceTarget)
        assertFalse(content.explicitPass)
    }

    @Test
    fun skipsPendingVoiceReadOnlyAndExplicitPass() {
        val pending = voiceOnly.copy(parts = listOf(voiceTool.copy(output = emptyList())))
        assertNull(resolveHeartbeatReplyContent(pending, listOf(pending), allowVoice = true).voiceTarget)
        assertNull(resolveHeartbeatReplyContent(voiceOnly, listOf(voiceOnly), allowVoice = false).voiceTarget)

        val pass = UIMessage.assistant("[PASS]")
        val skipped = resolveHeartbeatReplyContent(pass, listOf(voiceOnly, pass), allowVoice = true)
        assertTrue(skipped.explicitPass)
        assertEquals("", skipped.text)
        assertNull(skipped.voiceTarget)
    }

    @Test
    fun persistsPlayableAnnotationAndFallsBackToTranscriptWithoutVoiceToolHistory() {
        val evidence = UIMessagePart.Image("file:///images/heartbeat-sentinel.jpg")
        val textPart = UIMessagePart.Text(spokenText)
        val audio = ChatVoiceAudioSegment(spokenText, "file:///upload/heartbeat.mp3", "MP3", 24_000)
        val annotation = UIMessageAnnotation.ChatVoiceReply(listOf(
            ChatVoiceReplySegment(ChatVoiceReplySegmentType.VOICE, spokenText, listOf(audio))
        ))
        val synthesized = voiceOnly.copy(parts = listOf(voiceTool, textPart), annotations = listOf(annotation))
        val playable = voiceOnly.heartbeatDeliveryMessage(spokenText, synthesized, listOf(evidence))
        assertEquals(voiceOnly.id, playable.id)
        assertEquals(listOf(textPart, evidence), playable.parts)
        assertEquals(audio, playable.chatVoiceReply()?.segments?.single()?.audioSegments?.single())

        val failedSynthesis = synthesized.copy(annotations = emptyList())
        val fallback = voiceOnly.heartbeatDeliveryMessage(spokenText, failedSynthesis, listOf(evidence))
        assertEquals(listOf(textPart, evidence), fallback.parts)
        assertNull(fallback.chatVoiceReply())
    }
}
