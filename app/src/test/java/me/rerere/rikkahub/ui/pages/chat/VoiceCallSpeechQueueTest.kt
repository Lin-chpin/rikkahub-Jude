package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceCallSpeechQueueTest {
    @Test
    fun decimalSpeedIsNotASentenceBoundaryAndQueuedSpeechKeepsItsOwnPace() {
        val state = VoiceCallSpeechPlaybackState(initialReplyPending = true)
        state.queueReply("慢点。", "[pace:slow]慢点。", false, false)
        val first = requireNotNull(state.queuedSegment(0))
        state.queueReply("慢点。快走。好了。", "[pace:slow]慢点。[speed:1.12]快走。好了。", true, false)

        assertEquals(0.88f, first.playbackSpeed)
        assertEquals(first, state.queuedSegment(0))
        assertEquals(0.98f, state.queuedSegment(1)?.playbackSpeed)
        assertEquals("快走。", state.queuedSegment(1)?.text)
        assertEquals(1.0f, state.queuedSegment(2)?.playbackSpeed)
        assertEquals(9, state.queuedSegment(2)?.endLength)
        assertNull(state.queuedSegment(3))
    }

    @Test
    fun quotedSpeechSkipsNarrationAndUpdatesEqualLengthPaceChanges() {
        val state = VoiceCallSpeechPlaybackState(initialReplyPending = true)
        state.queueReply("甲。乙。", "旁白。“[pace:slow]甲。[pace:fast]乙。”", true, true)
        assertEquals(0.88f, state.queuedSegment(0)?.playbackSpeed)
        assertEquals(0.98f, state.queuedSegment(1)?.playbackSpeed)
        state.queueReply("甲。乙。", "旁白。“[pace:fast]甲。[pace:slow]乙。”", true, true)
        assertEquals(1.14f, state.queuedSegment(0)?.playbackSpeed)
        assertEquals(1.04f, state.queuedSegment(1)?.playbackSpeed)
    }

    @Test
    fun quotedSpeechKeepsEmotionFallbackAndExplicitPriority() {
        val segments = "甲\n乙\n丙".voiceCallPlaybackSegments(
            "[sad]“甲” [pace:fast][sad]“乙” [sad]旁白“丙”", quotedOnly = true,
        )
        assertEquals(listOf(0.88f, 0.98f, 1f), segments.map { it.playbackSpeed })
    }

    @Test
    fun repeatedNarrationDoesNotStealQuotePace() {
        val segments = "甲\n甲".voiceCallPlaybackSegments("甲。[pace:fast]“甲” 甲。[pace:slow]「甲」", quotedOnly = true)
        assertEquals(listOf(1.14f, 1.04f), segments.map { it.playbackSpeed })
    }

    @Test
    fun quotedPhrasesWithoutPunctuationKeepOutsideDecimalMarkerAndInsideEmotion() {
        val spoken = "甲\n[happy]乙"
        val segments = spoken.voiceCallPlaybackSegments("[pace:0.85]“甲”“[happy]乙”", quotedOnly = true)
        assertEquals(0.9071f, requireNotNull(segments[0].playbackSpeed), 0.001f)
        assertEquals(1.0071f, requireNotNull(segments[1].playbackSpeed), 0.001f)
    }

    @Test
    fun realtimeUsesSpokenSentenceStartEvenWhenMoreTextIsAlreadyGenerated() {
        val alignment = VoiceCallAudioAlignment()
        val spoken = "甲。乙。丙"
        val segments = spoken.voiceCallPlaybackSegments("[pace:slow]甲。[pace:fast]乙。丙")
        assertTrue(alignment.append("""{"chars":["甲","。","乙","。","丙"],
            "char_start_times_ms":[0,200,1600,1900,2400],"char_durations_ms":[200,20,300,20,100]}"""))
        fun speed(ms: Long) = segments.voiceCallSpeedAt(ms, 3000, alignment.visibleTextLength(spoken, ms))
        assertEquals(0.88f, speed(1599), 0f)
        assertEquals(0.98f, speed(1600), 0f)
        assertEquals(1f, speed(2400), 0f)
    }

    @Test
    fun wholeReplyUsesMediaPositionAndFallsBackToEstimatedDuration() {
        val segments = "甲。乙。丙。".voiceCallPlaybackSegments("甲。[pace:slow]乙。[pace:fast]丙。")
        assertEquals(1f, segments.voiceCallSpeedAt(1999, 6000), 0f)
        assertEquals(0.90f, segments.voiceCallSpeedAt(2000, 6000), 0f)
        assertEquals(1f, segments.voiceCallSpeedAt(4000, 6000), 0f)
        assertEquals(0.90f, segments.voiceCallSpeedAt(1000), 0f)
        assertEquals(1f, segments.voiceCallSpeedAt(2000), 0f)
    }

    @Test
    fun replacingPendingReplyInvalidatesItsPreconnectionBeforeNewMessageExists() {
        val state = VoiceCallSpeechPlaybackState(initialReplyPending = false)
        state.beginReply()
        state.synchronizeMessage("previous-reply")
        state.revealThrough(20)
        val previousGeneration = state.replyGeneration

        // Both requests can be observed with pending=true in the same Compose frame.
        state.interruptReply("previous-reply")
        state.beginReply()

        assertTrue(state.replyPending)
        assertNotEquals(previousGeneration, state.replyGeneration)
        assertNull(state.activeMessageId())
        assertEquals(0, state.visibleTextLength)
        assertEquals(20, state.visibleTextOverride("previous-reply"))
    }

    @Test
    fun replacesOnlyTheFirstSegmentAndAppendsTheRest() {
        val queue = VoiceCallSpeechQueue()

        assertTrue(queue.flushForNextSegment())
        assertFalse(queue.flushForNextSegment())
        assertFalse(queue.flushForNextSegment())
    }
}
