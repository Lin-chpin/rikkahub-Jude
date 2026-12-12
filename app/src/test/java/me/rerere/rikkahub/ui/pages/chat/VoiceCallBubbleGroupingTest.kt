package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.VoiceCallAudioSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallBubbleGroupingTest {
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
