package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.REQUEST_VOICE_CALL_TOOL_NAME
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.ai.ui.VoiceCallAudioSegment
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.voice.VoiceCallSpeechSource
import me.rerere.rikkahub.data.voice.consumePendingVoiceCallEndedEvent
import me.rerere.rikkahub.data.voice.standaloneVoiceCallRecord
import me.rerere.rikkahub.ui.pages.chat.VoiceCallSpeechPlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class VoiceCallFinalizationTest {
    @Test(timeout = 5000)
    fun redialWaitsForRecordButNotAudioAndLateCompletionLeavesNewCallAlone() = runBlocking {
        val queue = VoiceCallFinalizations(this)
        val id = Uuid.random()
        val releaseGeneration = CompletableDeferred<Unit>()
        val releaseAudio = CompletableDeferred<Unit>()
        val releaseNewRecord = CompletableDeferred<Unit>()
        val generation = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { releaseGeneration.await() }
            }
        }
        val first = queue.start(id, generation) { publish ->
            assertTrue(generation.isCompleted)
            publish()
            releaseAudio.await()
        }
        assertTrue(generation.isCancelled)
        val firstBarrier = checkNotNull(queue.pendingRecord(id))
        assertFalse(firstBarrier.isCompleted)
        assertNull(queue.pendingRecord(Uuid.random()))
        releaseGeneration.complete(Unit)
        firstBarrier.join()
        assertFalse(first.isCompleted)
        val second = queue.start(id, null) { publish ->
            releaseNewRecord.await()
            publish()
        }
        val secondBarrier = checkNotNull(queue.pendingRecord(id))
        releaseAudio.complete(Unit)
        first.join()
        assertSame(secondBarrier, queue.pendingRecord(id))
        releaseNewRecord.complete(Unit)
        second.join()
        assertNull(queue.pendingRecord(id))
    }

    @Test
    fun incomingCallClosedBeforeFirstWordUpdatesOnlyItsToolAndPreservesSelection() {
        val tool = UIMessagePart.Tool("original", REQUEST_VOICE_CALL_TOOL_NAME, "{}")
        val invitation = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))
        val selected = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool.copy(toolCallId = "other")))
        val original = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode(messages = listOf(invitation, selected), selectIndex = 1)),
        )
        val close = VoiceCallFinalization(VoiceCallSpeechSource(), "original", null, 1, {}, { emptyMap() })
        val saved = original.finishVoiceCall(close, emptyMap()) { error("Unrelated tool cancelled") }
        val node = saved.messageNodes.single()
        assertSame(selected, node.currentMessage)
        assertTrue((node.messages.first().parts.single() as UIMessagePart.Tool).isExecuted)
    }

    @Test
    fun lateAudioKeepsTheConsumedEventAndCannotResurrectDeletedRecords() {
        val user = UIMessage.user("call")
        val next = UIMessage.user("next")
        val call = VoiceCallSpeechSource().apply { includeUser(user.id) }
        val close = VoiceCallFinalization(call, null, null, 3, {}, { emptyMap() })
        val original = Conversation(assistantId = Uuid.random(), messageNodes = listOf(user.toMessageNode()))
        val saved = original.finishVoiceCall(close, emptyMap()) { it }
        assertSame(saved, saved.finishVoiceCall(close, emptyMap()) { it })
        val consumed = saved.consumePendingVoiceCallEndedEvent().conversation
        val current = consumed.copy(messageNodes = consumed.messageNodes + next.toMessageNode())
        val clip = listOf(VoiceCallAudioSegment("test", "audio", "WAV"))
        val audio = mapOf(user.id.toString() to clip, next.id.toString() to clip)
        val result = current.withFinalVoiceCallAudio(call.callId, audio)
        val record = checkNotNull(result.standaloneVoiceCallRecord(call.callId))
        assertFalse(record.pendingEndedEvent)
        assertEquals(mapOf(user.id.toString() to clip), record.audioSegmentsByMessageId)
        assertEquals(next, result.messageNodes.last().currentMessage)
        assertSame(original, original.withFinalVoiceCallAudio(call.callId, audio))
    }

    @Test(timeout = 5000)
    fun playbackStopDoesNotCancelFileAlreadyBeingWritten() = runBlocking {
        val state = VoiceCallSpeechPlaybackState(false)
        val release = CompletableDeferred<Unit>()
        var saved = false
        val writer = launch(start = CoroutineStart.UNDISPATCHED) {
            state.saveReceivedAudio {
                release.await()
                saved = true
            }
        }
        writer.cancel()
        val flush = launch(start = CoroutineStart.UNDISPATCHED) { state.awaitAudioSaves() }
        assertFalse(flush.isCompleted)
        release.complete(Unit)
        flush.join()
        assertTrue(saved)
    }
}
