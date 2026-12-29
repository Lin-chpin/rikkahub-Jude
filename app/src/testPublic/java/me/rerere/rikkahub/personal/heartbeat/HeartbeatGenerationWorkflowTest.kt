package me.rerere.rikkahub.personal.heartbeat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.GenerationChunk
import java.io.EOFException
import java.net.ConnectException
import javax.net.ssl.SSLHandshakeException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.supportsStickerProtocol
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Sticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class HeartbeatGenerationWorkflowTest {
    @Test
    fun handshakeEofRetriesOnceBeforeTheFirstChunk() = runBlocking {
        val clock = TestTimeSource()
        val waits = mutableListOf<Long>()
        val reply = GenerationChunk.Messages(listOf(UIMessage.assistant("ok")))
        var attempts = 0
        val chunks = flow {
            if (++attempts == 1) throw SSLHandshakeException("handshake").apply { initCause(EOFException()) }
            emit(reply)
        }.retryHeartbeatDisconnect(true, clock.markNow() + 60.seconds) {
            waits.add(it)
            clock += 3.seconds
        }.toList()
        assertEquals(listOf(reply), chunks)
        assertEquals(listOf(3000L), waits)
        assertEquals(2, attempts)
    }

    @Test
    fun disconnectNeverReplaysOutputOrExceedsBudget() = runBlocking {
        suspend fun checkFailure(
            error: Exception, live: Boolean = true, output: Boolean = false, budget: Int = 30,
            wakeAfter: Int = 3, expectedAttempts: Int = 1, expectedWaits: Int = 0,
        ) {
            val clock = TestTimeSource()
            var attempts = 0
            var waits = 0
            val failure = runCatching {
                flow {
                    attempts++
                    if (output) emit(GenerationChunk.Messages(listOf(prompt)))
                    throw error
                }.retryHeartbeatDisconnect(live, clock.markNow() + budget.seconds) {
                    waits++
                    clock += wakeAfter.seconds
                }.toList()
            }.exceptionOrNull()
            assertSame(error, failure)
            assertEquals(expectedAttempts, attempts)
            assertEquals(expectedWaits, waits)
        }
        checkFailure(ConnectException(), expectedAttempts = 2, expectedWaits = 1)
        checkFailure(EOFException(), expectedAttempts = 2, expectedWaits = 1)
        checkFailure(SSLHandshakeException("late"), output = true)
        checkFailure(ConnectException(), live = false)
        checkFailure(EOFException(), budget = 7)
        checkFailure(EOFException(), wakeAfter = 28, expectedWaits = 1)
        checkFailure(IOException())
        checkFailure(CancellationException("cancel").apply { initCause(EOFException()) })
    }

    private val prompt = UIMessage.user("heartbeat")
    private val tool = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool("id", "generate_image", "{}", listOf(UIMessagePart.Text("ok")))),
    )

    @Test
    fun repeatedRepliesPassThroughUnlessTheModelDeclines() {
        fun passed(text: String) = resolveHeartbeatReplyContent(
            UIMessage.assistant(text), emptyList(), allowVoice = false,
        ).modelPassed()
        repeat(3) { assertFalse(passed("记得吃药")) }
        assertTrue(passed("[PASS]"))
        assertTrue(passed("   "))
    }

    @Test
    fun heartbeatUsesStickerProtocol() {
        assertTrue(supportsStickerProtocol("Heartbeat"))
        assertFalse(supportsStickerProtocol("Other"))
    }

    @Test
    fun bindsFinalDeliveryWithoutReplacingTextOrToolCalls() = runBlocking {
        val sticker = Sticker(url = "file:///cat.png", description = "开心")
        val text = "早上好[表情:开心]"
        val calls = requireNotNull(heartbeatToolCalls(listOf(tool)))
        val delivery = tool.heartbeatDeliveryMessage(text, null, emptyList(), calls)
        val bound = delivery.bindHeartbeatStickers(Assistant(enableStickers = true), listOf(sticker)) {
            assertEquals(setOf("开心"), it)
            emptyMap()
        }
        assertEquals(delivery.parts, bound.parts)
        assertEquals(calls, bound.annotations.first())
        assertEquals(
            UIMessageAnnotation.Sticker(sticker.id, sticker.url, "[表情:开心]", delivery.id.toString(), 0),
            bound.annotations.last(),
        )
        val other = Sticker(url = "file:///dog.png", description = "困")
        var latest = listOf(other, sticker.copy(description = "已编辑"))
        bound.recordHeartbeatStickerUsage { latest = it(latest) }
        assertEquals(other, latest.first())
        assertEquals("已编辑", latest.last().description)
        assertTrue(latest.last().lastUsedAt > 0)
        bound.recordHeartbeatStickerUsage { throw IOException() }
    }

    @Test
    fun skipsDisabledLibraryAndPlainTextAndUsesSemanticFallback() = runBlocking {
        val sticker = Sticker(url = "file:///cat.png", description = "小猫")
        val assistant = Assistant(enableStickers = true)
        val tagged = UIMessage.assistant("[表情:打招呼]")
        val plain = UIMessage.assistant("你好")
        val library = listOf(sticker)
        assertSame(tagged, tagged.bindHeartbeatStickers(assistant.copy(enableStickers = false), library) { error("lookup") })
        assertSame(tagged, tagged.bindHeartbeatStickers(assistant, listOf(sticker.copy(enabled = false))) { error("lookup") })
        assertSame(plain, plain.bindHeartbeatStickers(assistant, library) { error("lookup") })
        plain.recordHeartbeatStickerUsage { error("update") }
        val bound = tagged.bindHeartbeatStickers(assistant, library) { mapOf("打招呼" to setOf(sticker.id)) }
        assertEquals(sticker.id, bound.annotations.filterIsInstance<UIMessageAnnotation.Sticker>().single().stickerId)
    }

    @Test
    fun skipsLeadingOrphanAssistantAndToolPrefix() {
        val history = listOf(UIMessage.user("a"), tool, UIMessage.user("b"), UIMessage.assistant("c"))
        assertEquals(history + prompt, heartbeatRequestMessages(listOf(tool) + history, prompt))
        val orphan = listOf(tool, UIMessage.assistant("follow-up"))
        assertEquals(listOf(prompt), heartbeatRequestMessages(orphan, prompt))
    }

    @Test
    fun dropsTrailingUserMessagesBeforeAppendingHeartbeatPrompt() {
        val history = listOf(UIMessage.user("a"), UIMessage.assistant("b"), UIMessage.user("pending"))
        assertEquals(
            history.take(2) + prompt,
            heartbeatRequestMessages(history, prompt),
        )
    }
}
