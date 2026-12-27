package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.VoiceCallAudioSegment
import me.rerere.rikkahub.data.ai.VoiceCallAudioInputException
import me.rerere.rikkahub.data.voice.AudioTranscriptState
import me.rerere.rikkahub.service.ChatError
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallBubbleGroupingTest {
    @Test
    fun userAudioProjectsWaitingListeningSenseAndAsrUsingTheSameLiveAndHistoryPath() {
        val message = UIMessage.user("").copy(parts = listOf(UIMessagePart.Audio("file:///input.wav")))
        fun bubble(state: AudioTranscriptState) = message.voiceCallDisplayItems(
            currentAssistantId = null,
            textGenerationPending = false,
            transcriptState = { url ->
                assertEquals("file:///input.wav", url)
                state
            },
        ).single()

        assertEquals(VoiceCallDisplayItem.Text("等待 AI 听感…"), bubble(AudioTranscriptState.WaitingForAi))
        for (source in listOf("inline_model", "model:test")) {
            assertEquals(
                VoiceCallDisplayItem.Text("去湖边吧。", "（轻快）", "AI 原声听感"),
                bubble(AudioTranscriptState.Ready("听感：轻快\n原话：去湖边吧。", source)),
            )
        }
        assertEquals(
            VoiceCallDisplayItem.Text("去湖边吧。", sourceLabel = "ASR 识别"),
            bubble(AudioTranscriptState.Ready("去湖边吧。", "asr:test")),
        )
    }

    @Test
    fun paceMarkersAreHiddenFromAssistantSubtitlesAndDoNotBreakReplayMatching() {
        val message = UIMessage.assistant("[pace:slow]你好。[speed:1.12]再见。")
        val audio = VoiceCallAudioSegment("[pace:slow]你好。", "file:///voice.mp3", "MP3", startPositionMs = 0L)
        val history = message.voiceCallDisplayItems(
            audioSegmentsOverride = listOf(audio), currentAssistantId = null, textGenerationPending = false,
        )
        assertEquals(listOf("你好。", "再见。"), history.map { it.translationText })
        assertEquals(audio, (history.first() as VoiceCallDisplayItem.Voice).audioSegment)
        val streaming = UIMessage.assistant("[pace:fast]你好。[spe")
        val live = streaming.voiceCallDisplayItems(
            currentAssistantId = streaming.id.toString(), textGenerationPending = true,
        )
        assertEquals(listOf("你好。", null), live.map { it.translationText })
        val user = UIMessage.user("[pace:fast]你好。")
        assertEquals(user.toText(), user.voiceCallDisplayItems(
            currentAssistantId = null, textGenerationPending = false,
        ).single().translationText)
    }

    @Test
    fun callShowsOnlyNewErrorsFromThisConversationAndKeepsTheLocalWarning() {
        val id = Uuid.random()
        val old = ChatError(error = IllegalStateException("private provider data"), conversationId = id, timestamp = 10)
        val tracker = VoiceCallErrorTracker(id, 10, listOf(old))
        val warning = VoiceCallAudioInputException("音频输入被拒绝（HTTP 422），已切回 ASR")
        val current = ChatError(error = warning, conversationId = id, timestamp = 10)
        val errors = listOf(
            old, old.copy(id = Uuid.random(), timestamp = 9),
            old.copy(id = Uuid.random(), conversationId = Uuid.random()), current,
        )
        assertEquals(listOf(current), tracker.newErrors(errors))
        assertTrue(tracker.newErrors(errors.drop(1)).isEmpty())
        assertEquals(warning.message, warning.voiceCallErrorExplanation())
        assertTrue("private provider data" !in old.error.voiceCallErrorExplanation())
    }

    @Test
    fun liveLoadingBubbleOwnsTheTailUntilTheReplyFinishes() {
        val message = UIMessage.assistant("第一句。第二句。")
        val generating = message.voiceCallDisplayItems(
            currentAssistantId = message.id.toString(), textGenerationPending = true,
        )
        assertEquals(VoiceCallDisplayItem.Loading, generating.last())
        assertEquals(generating.lastIndex, lastVoiceCallBubbleTailIndex(generating))

        val finished = message.voiceCallDisplayItems(
            currentAssistantId = message.id.toString(), textGenerationPending = false,
        )
        assertEquals(2, finished.size)
        assertEquals(finished.lastIndex, lastVoiceCallBubbleTailIndex(finished))
        assertTrue(finished.last() is VoiceCallDisplayItem.Voice)
    }

    @Test
    fun savedWholeReplyAudioKeepsItsTailOnTheLastSentenceBeforeScreenshots() {
        val message = UIMessage.assistant("第一句。第二句。").copy(
            annotations = listOf(
                UIMessageAnnotation.VoiceCallImageAttachment("file:///first.jpg"),
                UIMessageAnnotation.VoiceCallImageAttachment("file:///second.jpg"),
            ),
        )
        val items = message.voiceCallDisplayItems(
            audioSegmentsOverride = listOf(VoiceCallAudioSegment(message.toText(), "file:///voice.mp3", "MP3")),
            currentAssistantId = null, textGenerationPending = false,
        )
        assertEquals(4, items.size)
        assertEquals(1, lastVoiceCallBubbleTailIndex(items))
        assertTrue(items[1] is VoiceCallDisplayItem.Voice)
        assertTrue(items.last() is VoiceCallDisplayItem.Image)
    }

    @Test
    fun userTextKeepsOneTailEvenWhenItsMessageEndsWithAnImage() {
        val message = UIMessage.user("看一下这张图").copy(
            annotations = listOf(UIMessageAnnotation.VoiceCallImageAttachment("file:///frame.jpg")),
        )
        val items = message.voiceCallDisplayItems(currentAssistantId = null, textGenerationPending = false)
        assertEquals(0, lastVoiceCallBubbleTailIndex(items))
        assertEquals(VoiceCallDisplayItem.Text(message.toText()), items.first())
    }

    @Test
    fun imageOnlyAndEmptyMessagesNeverReceiveATail() {
        val imageOnly = UIMessage.user("").copy(
            annotations = listOf(UIMessageAnnotation.VoiceCallImageAttachment("file:///frame.jpg")),
        ).voiceCallDisplayItems(currentAssistantId = null, textGenerationPending = false)
        assertEquals(-1, lastVoiceCallBubbleTailIndex(imageOnly))
        assertEquals(-1, lastVoiceCallBubbleTailIndex(emptyList()))
    }
}
