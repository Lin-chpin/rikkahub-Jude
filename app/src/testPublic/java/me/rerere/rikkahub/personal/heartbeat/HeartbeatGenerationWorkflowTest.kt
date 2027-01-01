package me.rerere.rikkahub.personal.heartbeat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.GenerationChunk
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.supportsStickerProtocol
import me.rerere.rikkahub.data.ai.tools.chatImageUrlsNewestFirst
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.Sticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.uuid.Uuid

class HeartbeatGenerationWorkflowTest {
    @Test
    fun scheduledWakeChecksOwnershipAndFallsBackOnlyForAnInvalidBinding() = runBlocking {
        val assistant = Uuid.random()
        val original = Uuid.random()
        val latest = Uuid.random()
        val plan = HeartbeatSchedulePlan(
            assistantId = assistant.toString(),
            targetScope = "current_chat",
            targetConversationId = original.toString(),
        )
        val bound = resolveScheduleTarget(plan, assistant, { assertEquals(original, it); assistant }) {
            error("A valid binding takes priority")
        }
        assertEquals(HeartbeatTarget(original, false), bound)
        for (owner in listOf(null, Uuid.random())) {
            assertEquals(HeartbeatTarget(latest, true), resolveScheduleTarget(plan, assistant, { owner }) { latest })
        }
        assertEquals(HeartbeatTarget(null, true), resolveScheduleTarget(plan, assistant, { null }) { null })
        val invalid = plan.copy(targetConversationId = "invalid")
        assertEquals(HeartbeatTarget(latest, true), resolveScheduleTarget(invalid, assistant, { error("invalid") }) { latest })
        for (scope in listOf(null, "latest_chat")) {
            val unbound = plan.copy(targetScope = scope)
            assertEquals(HeartbeatTarget(latest, false), resolveScheduleTarget(unbound, assistant, { error("unbound") }) { latest })
        }
        val snapshot = scheduleSnapshot(listOf(plan, invalid, HeartbeatSchedulePlan()))
        assertEquals("2", snapshot["currentChatCount"].toString())
        assertEquals("1", snapshot["latestChatCount"].toString())
        assertEquals("1", snapshot["boundConversationCount"].toString())
        assertFalse(snapshot.toString().contains(original.toString()))
        assertFalse(snapshot.toString().contains(assistant.toString()))
    }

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
        checkFailure(ConnectException(), expectedAttempts = 3, expectedWaits = 2)
        checkFailure(EOFException(), expectedAttempts = 3, expectedWaits = 2)
        checkFailure(SocketException(), budget = 13, expectedAttempts = 2, expectedWaits = 1)
        checkFailure(SocketTimeoutException(), expectedAttempts = 3, expectedWaits = 2)
        checkFailure(SocketTimeoutException(), output = true)
        checkFailure(SSLHandshakeException("late"), output = true)
        checkFailure(ConnectException(), live = false)
        checkFailure(EOFException(), budget = 7)
        checkFailure(EOFException(), wakeAfter = 28, expectedWaits = 1)
        checkFailure(IOException())
        checkFailure(CancellationException("cancel").apply { initCause(EOFException()) })
    }

    @Test
    fun liveRunChecksNetworkBeforeEachRequestAndRetriesAtMostTwice() = runBlocking {
        val clock = TestTimeSource()
        val events = mutableListOf<String>()
        val network = HeartbeatNetworkReadiness(
            ready = { events += "ready"; true },
            subscribe = { error("ready networks need no callback") },
        )
        val errors = listOf(UnknownHostException(), SocketException(), SocketTimeoutException())
        var attempts = 0
        val failure = runCatching {
            flow<GenerationChunk> {
                events += "request"
                throw errors[attempts++]
            }.retryHeartbeatDisconnect(true, clock.markNow() + 60.seconds, network) {
                events += "wait $it"
                clock += it.milliseconds
            }.toList()
        }.exceptionOrNull()
        assertSame(errors.last(), failure)
        assertEquals(
            listOf("ready", "request", "wait 3000", "ready", "request", "wait 6000", "ready", "request"),
            events,
        )
        events.clear()
        flow<GenerationChunk> { events += "test" }
            .retryHeartbeatDisconnect(false, clock.markNow() + 60.seconds, network).toList()
        assertEquals(listOf("test"), events)
    }

    @Test
    fun toolOutputOnRetryPreventsAnotherRequest() = runBlocking {
        val clock = TestTimeSource()
        var attempts = 0
        val timeout = SocketTimeoutException()
        val failure = runCatching {
            flow {
                if (++attempts == 1) throw UnknownHostException()
                emit(GenerationChunk.Messages(listOf(tool)))
                throw timeout
            }.retryHeartbeatDisconnect(true, clock.markNow() + 60.seconds) {
                clock += it.milliseconds
            }.toList()
        }.exceptionOrNull()
        assertSame(timeout, failure)
        assertEquals(2, attempts)
    }

    @Test
    fun networkWaitReservesTenSecondsAndUnregistersOnReadinessTimeoutAndCancellation() = runBlocking {
        val clock = TestTimeSource()
        val start = clock.markNow()
        assertEquals(0L, heartbeatNetworkWaitMillis(start + 10.seconds))
        assertEquals(750L, heartbeatNetworkWaitMillis(start + 10_750.milliseconds))
        assertEquals(8_000L, heartbeatNetworkWaitMillis(start + 60.seconds))
        var ready = true
        var immediate = false
        var subscriptions = 0
        var closed = 0
        val network = HeartbeatNetworkReadiness(
            ready = { ready },
            subscribe = { signal ->
                subscriptions++
                if (immediate) {
                    clock += 150.milliseconds
                    signal()
                    signal()
                }
                AutoCloseable { closed++ }
            },
            clock = clock,
        )
        assertEquals(0L, network.awaitNetwork(start + 60.seconds))
        ready = false
        assertEquals(0L, network.awaitNetwork(start + 10.seconds))
        assertEquals(0, subscriptions)
        immediate = true
        assertEquals(150L, network.awaitNetwork(start + 60.seconds))
        assertEquals(1, closed)
        immediate = false
        network.awaitNetwork(clock.markNow() + 10_010.milliseconds)
        assertEquals(2, closed)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { network.awaitNetwork(start + 60.seconds) }
        assertEquals(3, subscriptions)
        job.cancelAndJoin()
        assertEquals(3, closed)
    }

    @Test
    fun retryRechecksBudgetAfterNetworkRecovery() = runBlocking {
        val clock = TestTimeSource()
        var probes = 0
        var requests = 0
        val network = HeartbeatNetworkReadiness(
            ready = { ++probes == 1 },
            subscribe = { ready ->
                clock += 25.seconds
                ready()
                AutoCloseable {}
            },
            clock = clock,
        )
        val disconnect = SocketException()
        val failure = runCatching {
            flow<GenerationChunk> { requests++; throw disconnect }
                .retryHeartbeatDisconnect(true, clock.markNow() + 30.seconds, network) {
                    clock += it.milliseconds
                }.toList()
        }.exceptionOrNull()
        assertSame(disconnect, failure)
        assertEquals(1, requests)
    }

    private val prompt = UIMessage.user("heartbeat")
    private val tool = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool("id", "generate_image", "{}", listOf(UIMessagePart.Text("ok")))),
    )

    private fun partiallyLoaded(vararg visible: UIMessage) = Conversation(
        assistantId = Uuid.random(),
        messageNodes = visible.map { MessageNode.of(it) },
        compressedMessageNodeIds = setOf(Uuid.random()),
        compressedSummary = "summary",
        hasUnloadedCompressedNodes = true,
        unloadedCompressedNodeCount = 1,
    )

    @Test
    fun compressedPrefixUsesLoadedActivityAndSkipsPendingTools() = runBlocking {
        val user = UIMessage.user("recent")
        val pending = tool.copy(id = Uuid.random(), parts = listOf(UIMessagePart.Tool("pending", "generate_image", "{}")))
        val chat = partiallyLoaded(user, tool, pending)
        val last = chat.lastHeartbeatMessageForDelivery { error("The loaded suffix contains the last completed reply") }
        assertEquals(tool, last)
        assertEquals(listOf(user, tool), chat.heartbeatGenerationMessages())
    }

    @Test
    fun hiddenUserOnlyBlocksDeliveryAcrossAGap() = runBlocking {
        val visible = UIMessage.user("earlier")
        val hidden = UIMessage.user("archived")
        val pending = tool.copy(parts = listOf(UIMessagePart.Tool("pending", "generate_image", "{}")))
        val chat = partiallyLoaded(visible, pending).let { conversation ->
            conversation.copy(unloadedGapsBefore = setOf(conversation.messageNodes.last().id))
        }
        var reads = 0
        val last = chat.lastHeartbeatMessageForDelivery { matches ->
            reads++
            listOf(visible, hidden, pending).lastOrNull(matches)
        }
        assertEquals(1, reads)
        assertEquals(hidden, last)
        assertEquals(HeartbeatDeliveryBlock.USER_REPLY_PENDING, heartbeatConversationBlock(last?.role, false))
        assertEquals(listOf(visible), chat.heartbeatGenerationMessages())
    }

    @Test
    fun expandingHistoryNeverRestoresArchivedActivityOrImagesToHeartbeat() = runBlocking {
        val older = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image("older")))
        val newer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Image("newer")))
        val chat = partiallyLoaded(newer)
        val full = chat.copy(
            messageNodes = listOf(MessageNode(chat.compressedMessageNodeIds.single(), listOf(older))) + chat.messageNodes,
            hasUnloadedCompressedNodes = false,
            unloadedCompressedNodeCount = 0,
        )
        for (conversation in listOf(chat, full)) {
            assertEquals(newer, conversation.lastHeartbeatMessageForDelivery { error("Last reply is visible") })
            val history = conversation.heartbeatGenerationMessages()
            assertEquals(listOf(newer), history)
            assertEquals(listOf("newer"), chatImageUrlsNewestFirst(history))
            val context = HeartbeatPromptContext.build("", history)
            assertTrue(context.contains("No user message is available in the current context."))
            assertFalse(context.contains("since the user's last message"))
            assertEquals(listOf(prompt), heartbeatRequestMessages(history, prompt))
        }
    }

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
