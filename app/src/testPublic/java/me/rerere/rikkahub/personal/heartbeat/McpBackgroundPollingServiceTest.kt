package me.rerere.rikkahub.personal.heartbeat

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.writeTaskRecord
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.model.Conversation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.mcp.McpTaskControl
import me.rerere.common.android.McpSessionEndReason
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ToolExecutionException
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.MemoryScope
import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.uuid.Uuid

class McpBackgroundPollingServiceTest {
    private val target = PollTarget(Uuid.random(), "open_watch_cinema_tick")
    private val id = target.server
    private val values = mutableMapOf<String, Any>()
    private val events = mutableListOf<Pair<String, String>>()
    private val prefs = proxy<SharedPreferences> { name, args ->
        when (name) {
            "getAll" -> values.toMap()
            "getBoolean", "getString", "getLong" -> values[args[0]] ?: args[1]
            "edit" -> editor()
            else -> error(name)
        }
    }
    private fun editor(): SharedPreferences.Editor {
        val changes = mutableMapOf<String, Any?>()
        lateinit var edit: SharedPreferences.Editor
        edit = proxy { name, args ->
            when (name) {
                "putBoolean", "putLong", "putString" -> edit.also { changes[args[0] as String] = args[1] }
                "remove" -> edit.also { changes[args[0] as String] = null }
                "apply" -> changes.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
                else -> error(name)
            }
        }
        return edit
    }

    private inline fun <reified T> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args.orEmpty())
        } as T

    private fun controller() = McpPollingPause(prefs) { trigger, cause -> events.add(trigger to cause) }

    private val tick = McpTool(name = target.tool)
    private val owner = Assistant(mcpServers = setOf(id))

    private fun McpPollingPause.select(
        token: Any?,
        activity: Long? = 10,
        bound: Boolean = true,
        tools: List<McpTool> = listOf(tick),
    ): List<PollTarget> {
        val assistant = if (bound) owner else owner.copy(mcpServers = emptySet())
        val server = McpServerConfig.SseTransportServer(id, McpCommonOptions(tools = tools))
        val settings = Settings(assistantId = owner.id, assistants = listOf(assistant), mcpServers = listOf(server))
        val activations = activity?.let { mapOf(id to McpWindowActivation(owner.id, it)) }.orEmpty()
        return select(settings, if (token != null) mapOf(id to token) else emptyMap(), activations).map { it.target }
    }

    @Test
    fun upgradePurgesManualStopAndTimers() {
        values["paused:$id"] = true
        values["pause_reason:$id"] = "manual_notification"
        values["silent:$id"] = true
        values["start:$id"] = 1L
        values["owner:$id"] = owner.id.toString()
        values["chat:$id"] = Uuid.random().toString()
        values["other"] = true
        val pauses = controller()
        pauses.coldStart()
        assertEquals(mapOf("other" to true), values)
        assertTrue(pauses.select(null, activity = null).isEmpty())
        assertTrue(pauses.select(Any(), activity = null).isEmpty())
        assertEquals(listOf(target), pauses.select(null))
    }

    @Test
    fun rebuiltTargetIsActiveOnlyForSameServerAndTool() {
        val replacement = target.copy()
        assertNotSame(target, replacement)
        assertTrue(target.sessionActive(listOf(replacement)))
        assertFalse(target.sessionActive(listOf(target.copy(server = Uuid.random()))))
        assertFalse(target.sessionActive(listOf(target.copy(tool = "other"))))
        assertFalse(target.sessionActive(emptyList()))
    }

    @Test
    fun onlyNewConnectionOrManualSuccessResumesNetworkPause() {
        val token = Any()
        val pauses = controller()
        pauses.pause(id, token, 10)
        assertTrue(pauses.select(null).isEmpty())
        assertTrue(pauses.select(token, tools = emptyList()).isEmpty())
        assertTrue(pauses.select(token, bound = false).isEmpty())
        assertTrue(pauses.select(token).isEmpty())
        assertEquals(listOf(target), pauses.select(Any()))
        pauses.pause(id, token, 10)
        assertEquals(listOf(target), pauses.select(token, 11))
        assertEquals(listOf("mcp_reconnected", "manual_tool_call"), events.map { it.first })
        pauses.pause(id, token, 11)
        assertTrue(values.isEmpty())
        assertEquals(listOf(target), controller().select(token, 11))
    }

    @Test
    fun inferenceUsesOwnerMemoryAndOtherApprovedTools() = runBlocking {
        val memory = AssistantMemory(7, "test")
        assertEquals(listOf(memory), loadPollingMemories(owner.copy(enableMemory = true)) { scope ->
            assertEquals(MemoryScope.assistant(owner.id), scope)
            listOf(memory)
        })
        assertTrue(loadPollingMemories(owner.copy(enableMemory = false)) { error("disabled") }.isEmpty())
        val send = McpTool(name = "send_danmaku")
        val tools = listOf(tick, send, McpTool(name = "restricted", needsApproval = true))
        val server = McpServerConfig.SseTransportServer(id, McpCommonOptions(tools = tools))
        val state = Settings(assistantId = owner.id, assistants = listOf(owner), mcpServers = listOf(server))
        assertEquals(listOf(id to send), pollingInferenceTools(state, owner, target))
        assertEquals(listOf(id to tick, id to send), pollingInferenceTools(state, owner, target.copy(server = Uuid.random())))
    }

    @Test
    fun switchingSessionsDrainsCancelledWriterAndClosesOnlyItsBoundCard() = runBlocking {
        val queue = McpPollingCoordinator(0)
        fun tick(id: String) = kotlinx.serialization.json.JsonObject(mapOf(
            "sessionId" to JsonPrimitive(id),
            "hasMaterial" to JsonPrimitive(true),
        ))
        queue.accept(tick("old"), emptyList(), 0)
        val old = requireNotNull(queue.session)
        val first = Uuid.random()
        old.bind(first)
        val writing = CompletableDeferred<Unit>()
        val worker = launch {
            try {
                writing.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    yield()
                    old.cardSaved = true
                }
            }
        }
        writing.await()
        queue.accept(tick("new"), emptyList(), 1)
        val closed = mutableListOf<Pair<Uuid, String>>()
        closePollingSession(old, worker) { window, id ->
            closed += window to id
            if (window == first) error("window deleted")
        }
        assertTrue(worker.isCompleted)
        assertEquals(listOf(first to old.taskId), closed)
        assertNotEquals(old.taskId, queue.taskId)
        assertNull(requireNotNull(queue.session).boundConversationId)
    }

    @Test
    fun manualStopInterruptsBothTickAndWriterAndBlocksSameRoomUntilTransition() = runBlocking {
        withTimeout(5000) {
            for (newId in listOf(true, false)) {
                val queue = McpPollingCoordinator(0)
                fun tick(room: String?, material: Boolean = true) = kotlinx.serialization.json.JsonObject(buildMap {
                    put("hasMaterial", JsonPrimitive(material))
                    if (room != null) put("sessionId", JsonPrimitive(room))
                })
                queue.accept(tick("a"), emptyList(), 0)
                val session = requireNotNull(queue.session)
                session.bind(id)
                session.cardSaved = true
                val closed = mutableListOf<String>()
                val unbound = mutableListOf<Long>()
                val binding = PollBinding(ActivatedPollTarget(target, id, 7)) { _, seq -> unbound += seq }
                val started = CompletableDeferred<Unit>()
                val work = launch {
                    assertTrue(runUntilManualEnd(queue, onEnd = { old ->
                        assertTrue(old.manuallyEnded)
                        closePollingSession(old, null) { _, task -> closed += task }
                    }, onStopping = { binding.stop(end = McpSessionEndReason.MANUAL_END) }) {
                        coroutineScope {
                            launch {
                                try {
                                    started.complete(Unit)
                                    awaitCancellation()
                                } finally {
                                    closed += "worker"
                                }
                            }
                            try {
                                awaitCancellation()
                            } finally {
                                closed += "tick"
                            }
                        }
                    })
                }
                started.await()
                McpTaskControl.finish(id, "unrelated")
                McpTaskControl.finish(Uuid.random(), session.taskId)
                assertFalse(session.manuallyEnded)
                assertTrue(unbound.isEmpty())
                assertTrue(work.isActive)
                McpTaskControl.finish(id, session.taskId)
                work.join()
                binding.stop()
                assertEquals(listOf(7L), unbound)
                assertEquals(McpSessionEndReason.MANUAL_END, binding.endReason)
                assertEquals(3, closed.size)
                assertEquals(setOf("worker", "tick"), closed.take(2).toSet())
                assertEquals(session.taskId, closed.last())
                assertNull(queue.session)
                queue.accept(tick("a"), emptyList(), 1)
                queue.accept(tick(null), emptyList(), 2)
                assertNull(queue.session)
                if (!newId) queue.accept(tick(null, false), emptyList(), 3)
                queue.accept(tick(if (newId) "b" else "a"), emptyList(), 4)
                assertNotEquals(session.taskId, requireNotNull(queue.taskId))
                McpTaskControl.finish(id, session.taskId)
                assertFalse(requireNotNull(queue.session).manuallyEnded)
            }
        }
    }

    @Test
    fun completedInferenceCanCommitAfterItsDeadlineWhileForegroundFinishes() = runBlocking {
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        val scope = CoroutineScope(SupervisorJob())
        val window = ConversationSession(conversation.id, conversation, scope) {}
        val foreground = CompletableDeferred<Unit>()
        window.setJob(foreground)
        val waiting = CompletableDeferred<Unit>()
        val reply = me.rerere.ai.ui.UIMessage.assistant("ready")
        var saved: Conversation? = null
        try {
            withTimeout(5000) {
                val release = launch {
                    waiting.await()
                    kotlinx.coroutines.delay(150)
                    foreground.complete(Unit)
                }
                val result = runPollingRound(timeoutMs = 100, infer = { PollResult.REPLIED }) { outcome ->
                    assertEquals(PollResult.REPLIED, outcome)
                    window.writeTaskRecord(
                        conversation.assistantId, "task", canUpdate = { waiting.complete(Unit); true },
                        transform = { _, _ -> McpTaskRecord("task", "server", "test", startedAtMs = 0) },
                        replyMessage = reply, exists = { true }, load = { conversation }, persist = { saved = it },
                    )?.replyDelivered == true
                }
                release.join()
                assertEquals(PollResult.REPLIED, result)
                assertEquals(reply.id, saved?.currentMessages?.lastOrNull()?.id)
            }
        } finally {
            foreground.cancel()
            scope.cancel()
        }
    }

    @Test
    fun inferenceTimeoutStillRunsAccountingWithoutAReply() = runBlocking {
        var accounted = false
        val result = runPollingRound(timeoutMs = 50, infer = { awaitCancellation() }) { outcome ->
            assertNull(outcome)
            kotlinx.coroutines.yield()
            accounted = true
            false
        }
        assertTrue(accounted)
        assertEquals(PollResult.FAILED, result)
    }

    @Test
    fun manualEndDoesNotWaitForFirstInsertBehindForegroundGeneration() = runBlocking {
        val queue = McpPollingCoordinator(0)
        queue.accept(kotlinx.serialization.json.JsonObject(mapOf("hasMaterial" to JsonPrimitive(true))), emptyList(), 0)
        val watch = requireNotNull(queue.session)
        val other = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        watch.bind(other.id)
        val scope = CoroutineScope(SupervisorJob())
        val window = ConversationSession(other.id, other, scope) {}
        val foreground = CompletableDeferred<Unit>()
        window.setJob(foreground)
        val inserting = CompletableDeferred<Unit>()
        val closed = mutableListOf<Uuid>()
        try {
            withTimeout(5000) {
                val runner = launch {
                    runUntilManualEnd(queue, onEnd = {
                        closePollingSession(it, null) { old, _ -> closed += old }
                    }) {
                        window.writeTaskRecord(
                            other.assistantId, watch.taskId,
                            canUpdate = {
                                inserting.complete(Unit)
                                watch.canUpdateCard(other.id, null)
                            },
                            transform = { _, _ -> McpTaskRecord(watch.taskId, "server", "test", startedAtMs = 0) },
                            exists = { true }, load = { other }, persist = { fail("late write") },
                        )
                    }
                }
                inserting.await()
                assertTrue(runner.isActive)
                McpTaskControl.finish(other.id, watch.taskId)
                runner.join()
                assertTrue(foreground.isActive)
                assertTrue(closed.isEmpty())
                assertNull(queue.session)
                assertEquals(other, window.state.value)
            }
        } finally {
            foreground.cancel()
            scope.cancel()
        }
    }

    @Test
    fun sessionEndReasonPersistsAcrossStandbyWithoutMaterialText() {
        val queue = McpPollingCoordinator(System.currentTimeMillis())
        val stats = PollStats(target, queue) { "a".repeat(24) }
        stats.event("started", conversationId = Uuid.random())
        assertEquals(JsonPrimitive("a".repeat(24)), McpPollingDiagnostics.snapshot()["conversation_tag"])
        for (reason in McpSessionEndReason.entries) {
            stats.event(if (reason == McpSessionEndReason.EXPIRED_3H) "watch_expired" else "watch_session_reset",
                endReason = reason)
            stats.event("tick_skipped")
            assertEquals(JsonPrimitive(reason.code), McpPollingDiagnostics.snapshot()["last_session_end_reason"])
        }
        stats.event("stopped", "mcp_disabled")
    }

    @Test
    fun authorizationAndProtocolErrorsCannotCompleteADisconnectStreak() {
        val queue = McpPollingCoordinator(0)
        repeat(19) { queue.failed(pollingErrorCategory(ConnectException())) }
        assertEquals(19, queue.failures)
        val revoked = ToolExecutionException("resolution", "mcp_tool_unavailable")
        queue.failed(pollingErrorCategory(revoked))
        assertEquals(0, queue.failures)
        repeat(25) {
            queue.failed(pollingErrorCategory(java.net.ProtocolException()))
            queue.failed(pollingErrorCategory(kotlinx.serialization.SerializationException("malformed")))
        }
        assertNull(queue.stopReason(1000))
        assertEquals(30L, queue.backoffPollSec)
        repeat(20) { queue.failed(pollingErrorCategory(ConnectException())) }
        assertEquals("consecutive_failures", queue.stopReason(2000))
    }

    @Test
    fun suspendedTickCannotDelayReclaimOrAnotherEligibleBatch() = runBlocking {
        val tick = launch { awaitCancellation() }
        try {
            val queue = McpPollingCoordinator(0)
            val meta = buildJsonObject { put("hasMaterial", true); put("minInferenceIntervalSec", 5) }
            queue.accept(meta, listOf(UIMessagePart.Text("first")), 0)
            val batch = requireNotNull(queue.take(0, true))
            queue.accept(meta, listOf(UIMessagePart.Text("next")), 1_000)
            val worker = async { PollResult.PASS to 2_000L }
            withTimeout(2_000) { awaitPollingChange(tick, worker, 45_000) }
            val (result, finished) = worker.await()
            queue.finishInference(result, batch, finished)
            withTimeout(2_000) { awaitPollingChange(tick, null, 1L) }
            assertTrue(tick.isActive)
            assertEquals(listOf(UIMessagePart.Text("next")), queue.take(7_000, true))
        } finally {
            tick.cancelAndJoin()
        }
    }

    @Test
    fun preemptionDrainsTheOldRequestAndMergesUrgentInputsWithoutRefreshingFrames() = runBlocking {
        val queue = McpPollingCoordinator(0)
        val meta = buildJsonObject { put("hasMaterial", true) }
        queue.accept(meta, listOf(UIMessagePart.Image("old")), 0)
        val attempt = PollAttempt(requireNotNull(queue.takeBatch(0, true)))
        val events = mutableListOf<String>()
        val worker = async<Pair<PollResult, Long>>(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                events.add("drained")
            }
        }
        val flight = RunningPoll(attempt, 0, worker)
        try {
            assertFalse(flight.yieldToUser(queue))
            val messages = List(2) { UIMessagePart.Text("用户弹幕：$it") }
            queue.accept(meta, messages.take(1), 16_000)
            assertTrue(flight.yieldToUser(queue))
            assertEquals(listOf("drained"), events)
            assertFalse(attempt.beginCommit())
            assertTrue(runCatching { attempt.beforeSend() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            queue.accept(meta, messages.drop(1), 16_001)
            val urgent = requireNotNull(queue.takeBatch(16_002, true))
            assertEquals(messages, urgent.urgentParts)
            assertTrue(urgent.normalParts.isEmpty())
            assertFalse(PollAttempt(urgent).preempt())
        } finally {
            worker.cancelAndJoin()
        }
    }

    @Test
    fun aSendOrCommitWinningTheRacePreventsCancellationAndReplay() = runBlocking {
        val meta = buildJsonObject { put("hasMaterial", true) }
        for (send in listOf(true, false)) {
            val queue = McpPollingCoordinator(0)
            queue.accept(meta, listOf(UIMessagePart.Text("first")), 0)
            val attempt = PollAttempt(requireNotNull(queue.takeBatch(0, true)))
            val job = CompletableDeferred<Pair<PollResult, Long>>()
            val flight = RunningPoll(attempt, 0, job)
            if (send) attempt.beforeSend() else assertTrue(attempt.beginCommit())
            val urgent = UIMessagePart.Text("用户弹幕：下一条")
            queue.accept(meta, listOf(urgent), 100)
            assertFalse(flight.yieldToUser(queue))
            assertTrue(job.complete(PollResult.PASS to 1000L))
            queue.finishInference(PollResult.PASS, attempt.batch.parts, 1000, attempt.sent)
            assertEquals(listOf(urgent), queue.take(4000, true))
        }
    }

    @Test
    fun explicitNoMaterialOverridesRemoteErrorsOnlyForPolling() = runBlocking {
        val raw = """{"content":[],"isError":true,"_meta":{"open-watch-cinema/bridgeHasMaterial":false}}"""
        val result = McpJson.decodeFromString<CallToolResult>(raw)
        val skipped = result.toMcpToolCallResult(true, polling = true) { error("unexpected disk write") }
        assertTrue(skipped.parts.isEmpty())
        assertEquals(JsonPrimitive(false), skipped.meta?.get("open-watch-cinema/bridgeHasMaterial"))
        val mixed = McpJson.decodeFromString<CallToolResult>(
            raw.replace("false", "true").replace("{\"open-watch", "{\"hasMaterial\":false,\"open-watch")
        )
        assertTrue(mixed.toMcpToolCallResult(true, polling = true) { error("unexpected disk write") }.parts.isEmpty())
        val errors = listOf(
            runCatching { result.toMcpToolCallResult(true) { error("unexpected disk write") } },
            runCatching {
                McpJson.decodeFromString<CallToolResult>(raw.replace("false", "true"))
                    .toMcpToolCallResult(true, polling = true) { error("unexpected disk write") }
            },
        )
        errors.forEach { assertEquals("remote_tool", pollingErrorCategory(requireNotNull(it.exceptionOrNull()))) }
        assertEquals("connection", pollingErrorCategory(ToolExecutionException("connection", "x", ConnectException())))
        assertEquals("timeout", pollingErrorCategory(RuntimeException(SocketTimeoutException())))
    }

}
