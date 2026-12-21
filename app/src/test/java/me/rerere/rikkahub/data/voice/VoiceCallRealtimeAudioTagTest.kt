package me.rerere.rikkahub.data.voice

import me.rerere.ai.ui.ChatVoiceReplySegment
import me.rerere.ai.ui.ChatVoiceReplySegmentType
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.service.sanitizeVoiceCallTextForSpeech
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.rikkahub.ui.components.message.transcriptForDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallRealtimeAudioTagTest {
    @Test
    fun displayRemovesAdjacentTagsAndTagOnlyLinesWithoutJoiningWords() {
        val text = " [softly][laughs] Hello   [gently] world \r\n [smiling] \n(laughs)， 你好 (旁注) "
        assertEquals("Hello world\n你好 (旁注)", text.stripVoiceCallAudioTagsForDisplay())
        assertEquals("", "[softly]\n (laughs)，[smiling] ".stripVoiceCallAudioTagsForDisplay())
    }

    @Test
    fun displayHoldsTrailingPartialTagOnlyWhileStreaming() {
        val text = "[laughs]你好 [soft"
        assertEquals("你好", text.stripVoiceCallAudioTagsForDisplay(streaming = true))
        assertEquals("你好 [soft", text.stripVoiceCallAudioTagsForDisplay())
        assertEquals("", "[".stripVoiceCallAudioTagsForDisplay(streaming = true))
        assertEquals("Hi", "Hi(lau".stripVoiceCallAudioTagsForDisplay(streaming = true))
        assertEquals("Hi", "Hi(laughs)".stripVoiceCallAudioTagsForDisplay(streaming = true))
        assertEquals("Hi(note", "Hi(note".stripVoiceCallAudioTagsForDisplay(streaming = true))
    }

    @Test
    fun immersiveDisplayAffectsOnlyVoiceAndRetainsOriginalTranscript() {
        val plain = ChatVoiceReplySegment(ChatVoiceReplySegmentType.TEXT, "原文[1] [笑哭] [laughs]")
        val voice = ChatVoiceReplySegment(ChatVoiceReplySegmentType.VOICE, "[laughs]你好")
        assertEquals(plain.text, plain.transcriptForDisplay(hideAudioTags = true))
        assertEquals("你好", voice.transcriptForDisplay(hideAudioTags = true))
        assertEquals("[laughs]你好", voice.transcriptForDisplay(hideAudioTags = false))
    }

    @Test
    fun holdsAnUnfinishedInlineTagUntilItsClosingBracketArrives() {
        assertEquals("你好 ", "你好 [laugh".withoutIncompleteVoiceCallAudioTag())
        assertEquals("你好 [laughs]", "你好 [laughs]".withoutIncompleteVoiceCallAudioTag())
    }

    @Test
    fun extractsInlineAudioTagsForVoiceBarDisplay() {
        assertEquals(
            listOf("[softly]", "[laughs]"),
            "[softly]你好。[laughs]".flexibleVoiceCallAudioTags(),
        )
    }

    @Test
    fun miniMaxTagsReachSpeechButNotHiddenTranscriptsOrHistory() {
        val provider = TTSProviderSetting.MiniMax(model = "speech-2.8-hd", voiceWorldbook = "Use interjections")
        val mode = VoiceCallAudioTagMode.DISABLED.forVoiceCallProvider(provider)
        VoiceCallAudioTag.entries.forEach { tag ->
            val script = "(${tag.word})Hello!"
            val message = UIMessage.assistant(script)
            val input = VoiceCallSpeechInput(message = message, tagMode = mode, finished = true)
            assertEquals(script, input.speechText().sanitizeVoiceCallTextForSpeech())
            assertEquals(script, input.displayText())
            assertEquals("Hello!", input.displayText().stripVoiceCallAudioTagsForDisplay())
            assertEquals("Hello!", message.withoutVoiceCallAudioTagsForNormalContext().toText())
        }
    }

    @Test
    fun parsesAndRemovesAngleBracketedMiniMaxEmotionControlMarkers() {
        val response = "__VOICE_CALL_EMOTION__: <happy>\n[softly]你好。"

        assertEquals("happy", response.voiceCallRealtimeEmotionOrNull())
        assertEquals("[softly]你好。", response.withoutVoiceCallRealtimeEmotionMarker())
    }
}
