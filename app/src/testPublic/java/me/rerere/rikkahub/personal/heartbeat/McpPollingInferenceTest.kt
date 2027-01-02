package me.rerere.rikkahub.personal.heartbeat

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.McpTaskStepKind
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.toMcpToolCallResult
import me.rerere.rikkahub.data.ai.executeGenerationTools
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.runtime.ExecutionScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.PollingState
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class McpPollingInferenceTest {
    @Test fun onlyBoundOwnerCanAuthorizeTheExactPollingTool() = runBlocking {
        val target = PollTarget(Uuid.random(), "open_watch_cinema_tick")
        val bound = Uuid.random()
        val owner = Assistant(mcpServers = setOf(target.server))
        val visible = Assistant(mcpServers = setOf(target.server))
        val tick = McpTool(name = target.tool)
        fun state(tool: McpTool = tick, original: Assistant = owner) = Settings(
            assistantId = visible.id, assistants = listOf(visible, original),
            mcpServers = listOf(McpServerConfig.SseTransportServer(target.server, McpCommonOptions(tools = listOf(tool)))),
        )
        suspend fun validate(settings: Settings, actual: Uuid? = owner.id) =
            validateBoundConversation(target, bound, settings) {
                assertEquals(bound, it)
                actual
            }
        assertEquals(bound, validate(state()))
        assertNull(validate(state(), null))
        assertNull(validate(state(original = owner.copy(mcpServers = emptySet()))))
        assertNull(validate(state(tick.copy(needsApproval = true))))
        assertNull(validate(state(tick.copy(enable = false))))
    }


    @Test fun onlyAnUndeliveredReplyChangesTheCompletedOutcome() {
        assertEquals(PollResult.BUSY, PollResult.REPLIED.afterCommit(false))
        assertEquals(PollResult.REPLIED, PollResult.REPLIED.afterCommit(true))
        assertEquals(PollResult.PASS, PollResult.PASS.afterCommit(false))
    }

    private val base = McpTaskRecord("task", "server", "观察", startedAtMs = 0)

    @Test
    fun eachGuardChecksTheLiveOwnerTailAndHiddenCard() = runBlocking {
        val id = Uuid.random()
        val owner = Uuid.random()
        val session = PollingSession(0).apply { bind(id) }
        val hidden = base.copy(taskId = session.taskId)
        val active = PollingState(assistantId = owner, canReceive = true, record = hidden)
        var latest: PollingState? = active.copy(record = null)
        var available = true
        var reads = 0
        suspend fun current() = session.checkedState(id, owner, load = { window, task ->
            assertEquals(id, window)
            assertEquals(session.taskId, task)
            reads++
            latest
        }, available = { available })

        assertNotNull(current())
        session.cardSaved = true
        assertNull(current())
        latest = active
        assertSame(hidden, current()?.record)
        latest = active.copy(canReceive = false)
        assertNull(current())
        latest = active.copy(assistantId = Uuid.random())
        assertNull(current())
        latest = active.copy(record = hidden.copy(active = false))
        assertNull(current())
        latest = active
        available = false
        assertNull(current())
        available = true
        latest = null
        assertNull(current())
        assertEquals(8, reads)
    }

    @Test
    fun oneBatchLeaseCoversReadsAndToolRoundsButEndsBeforeCommit() = runBlocking {
        var held = false
        var released = 0
        var time = 0L
        val reports = mutableListOf<String>()
        val result = McpPollingWakeLock(
            acquire = { assertEquals(210_000L, it); held = true },
            held = { held },
            release = { held = false; released++ },
            elapsed = { time }, uptime = { time / 2 }, report = { reports.add(it) },
        ).use { lock ->
            lock.triggered(0, -100)
            lock.readContext { assertTrue(held); time += 10 }
            runPollingRound(wakeLock = lock, infer = {
                repeat(2) {
                    lock.readGuard { assertTrue(held); time += 2 }
                    lock.modelStarted()
                    time += 3
                    lock.modelFinished()
                    lock.measureTool { assertTrue(held); time += 2 }
                }
                PollResult.REPLIED
            }) {
                assertFalse(held)
                time += 500
                true
            }
        }
        assertEquals(PollResult.REPLIED, result)
        assertEquals(1, released)
        val line = reports.single()
        assertTrue(line.contains("elapsedMs=24 uptimeMs=12 sleepMs=12"))
        assertTrue(line.contains("contextMs=10 guardMs=4 guards=2"))
        assertTrue(line.contains("queuedMs=100"))
        assertTrue(line.contains("models=2 modelMs=6 tools=2 toolMs=4"))
        assertTrue(line.contains("acquired=true heldAtEnd=true released=true"))
    }

    @Test
    fun cancellationAndFailedInitialReadsReleaseOnlyTheirOwnLease() = runBlocking {
        val held = mutableSetOf<String>()
        fun lease(key: String) = McpPollingWakeLock(
            acquire = { held.add(key) }, held = { key in held }, release = { held.remove(key) },
            elapsed = { 0L }, uptime = { 0L }, report = {},
        )
        var accounted = false
        val active = launch(start = CoroutineStart.UNDISPATCHED) {
            lease("active").use { lock ->
                runPollingRound(wakeLock = lock, infer = { awaitCancellation() }) {
                    assertNull(it)
                    assertTrue(held.isEmpty())
                    accounted = true
                    false
                }
            }
        }
        val failed = runCatching {
            lease("failed").use { lock -> lock.readContext<Unit> { error("read failed") } }
        }
        assertTrue(failed.isFailure)
        assertEquals(setOf("active"), held)
        active.cancelAndJoin()
        assertTrue(accounted)
        assertTrue(held.isEmpty())
    }

    @Test
    fun acquisitionAndReleaseFailuresDoNotSuppressAccounting() = runBlocking {
        for (granted in listOf(false, true)) {
            var report = ""
            val lock = McpPollingWakeLock(
                acquire = { if (!granted) throw SecurityException() },
                held = { granted }, release = { throw IllegalStateException() },
                elapsed = { 0L }, uptime = { 0L }, report = { report = it },
            )
            val result = runPollingRound(wakeLock = lock, infer = { PollResult.REPLIED }) {
                assertTrue("acquired=$granted" in report)
                assertTrue("released=false" in report)
                true
            }
            assertEquals(PollResult.REPLIED, result)
        }
    }

    @Test
    fun terminalReceiptsStopRemainingCallsAndModelContinuationAfterAccounting() = runBlocking {
        verifyTerminalReceipt("publish", """{"endTurn":true}""")
        verifyTerminalReceipt("cinema_post_message", """{"open-watch-cinema/endTurn":true}""")
        verifyTerminalReceipt("cinema_post_message", """{"endTurn":true,"open-watch-cinema/endTurn":false}""")
    }

    private suspend fun verifyTerminalReceipt(post: String, meta: String) {
        val raw = """{"content":[{"type":"text","text":"ok"}],"_meta":$meta}"""
        val args = buildJsonObject { put("message", "hello") }
        val calls = listOf(post, "second").map {
            UIMessagePart.Tool(toolCallId = it, toolName = it, input = args.toString())
        }
        val round = PollingRound()
        round.addUsage(TokenUsage(totalTokens = 23))
        val executed = mutableListOf<String>()
        val stop = executeGenerationTools(calls, ExecutionScope.MCP_POLLING, { round.endedByTool }) { tool ->
            executed += tool.toolName
            round.call(tool.toolName, args, fromPollingServer = true) {
                McpJson.decodeFromString<CallToolResult>(raw).toMcpToolCallResult(true) { error("no disk writes") }
            }
        }
        assertTrue(stop)
        assertEquals(listOf(post), executed)
        round.complete("pre-tool text")
        assertTrue(round.passed)
        assertNull(round.replyMessage(base, Uuid.random()))
        val saved = round.appendTo(base)
        assertEquals(23L, saved.totalTokens)
        assertEquals(1, saved.toolCallCount)
        assertTrue(saved.steps.single().succeeded)
        assertEquals("ok", saved.steps.single().outputText)
        executed.clear()
        assertFalse(executeGenerationTools(calls, ExecutionScope.NORMAL, { true }) { executed += it.toolName })
        assertEquals(listOf(post, "second"), executed)
    }

    @Test
    fun errorsAndNonBooleanOrUnrelatedReceiptsCannotEndAPollingTurn() = runBlocking {
        val post = "cinema_post_message"
        val raw = """{"content":[],"isError":false,"_meta":{"open-watch-cinema/endTurn":true}}"""
        for ((name, response) in listOf(
            post to raw.replace("true", "\"true\""),
            post to raw.replace("true", "false"),
            post to raw.replace("{\"open-watch", "{\"endTurn\":false,\"open-watch"),
            post to raw.replace("{\"open-watch", "{\"endTurn\":\"true\",\"open-watch"),
            "publish" to raw.replace("open-watch-cinema/", "").replace("false", "true"),
            "publish" to raw.replace("open-watch-cinema/", "").replace("true", "\"true\""),
            "other" to raw,
            post to raw.replace("false", "true"),
        )) {
            val round = PollingRound()
            val result = runCatching {
                round.call(name, buildJsonObject {}, fromPollingServer = true) {
                    McpJson.decodeFromString<CallToolResult>(response).toMcpToolCallResult(true) { error("no disk writes") }
                }
            }
            assertEquals(response.contains("\"isError\":true"), result.isFailure)
            assertFalse(round.endedByTool)
        }
    }

    @Test
    fun otherServersAndCancelledCallsCannotEndThePollingTurn() = runBlocking {
        val round = PollingRound()
        val raw = """{"content":[],"_meta":{"endTurn":true,"open-watch-cinema/endTurn":true}}"""
        round.call("cinema_post_message", buildJsonObject {}, fromPollingServer = false) {
            McpJson.decodeFromString<CallToolResult>(raw).toMcpToolCallResult(true) { error("no disk writes") }
        }
        assertFalse(round.endedByTool)
        val cancelled = runCatching {
            round.call("publish", buildJsonObject {}, fromPollingServer = true) {
                throw kotlinx.coroutines.CancellationException("cancelled")
            }
        }
        assertTrue(cancelled.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertFalse(round.endedByTool)
    }

    @Test
    fun pollingExcludesOnlyOwnedStreamAndApprovalToolsAndRechecksSession() = runBlocking {
        val target = PollTarget(Uuid.random(), "tick")
        val other = Uuid.random()
        val owner = Assistant(mcpServers = setOf(target.server, other))
        val definitions = McpCommonOptions(tools = listOf(
            McpTool(name = target.tool),
            McpTool(name = "restricted", needsApproval = true),
        ))
        val state = Settings(assistantId = owner.id, assistants = listOf(owner), mcpServers = listOf(
            McpServerConfig.SseTransportServer(target.server, definitions),
            McpServerConfig.SseTransportServer(other, definitions),
        ))
        var current = true
        val options = target.runtimeOptions { current }
        assertEquals(ExecutionScope.MCP_POLLING, options.scope)
        val calls = mutableListOf<Pair<Uuid, String>>()
        val tools = ChatToolFactory.pollingTools(state, owner, options) { server, name, _ ->
            calls += server to name
            emptyList()
        }
        options.beforeExecuteGuard()
        tools.single().execute(buildJsonObject {})
        assertEquals(listOf(other to target.tool), calls)
        current = false
        try {
            options.beforeExecuteGuard()
            fail("A stale polling session must yield before executing another tool")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // The polling worker maps this cancellation to BUSY.
        }
    }

    @Test
    fun pollingKeepsOnlyThreeOwnRepliesInOrderWithoutReplacingLocalHistory() {
        fun reply(text: String, owner: String = base.taskId) = requireNotNull(
            PollingRound().apply { complete(text) }.replyMessage(base.copy(taskId = owner), Uuid.random()),
        )
        val first = UIMessage.user("first")
        val another = UIMessage.user("next")
        val pending = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Tool(toolCallId = "t", toolName = "waiting", input = "{}"),
        ))
        val messages = listOf(
            first, reply("old"), reply("one"), another, reply("two"), reply("other", "other"), pending, reply("three"),
        )
        val conversation = Conversation.ofId(Uuid.random(), messages = messages.map { it.toMessageNode() })
        val history = conversation.pollingHistory(base.taskId)
        assertEquals(listOf("first", "one", "next", "two", "three"), history.map { it.toText() })
        assertEquals(listOf(0, 2, 3, 4, 7).map { messages[it].role }, history.map { it.role })
        assertEquals(listOf(first, another, pending), conversation.messagesForGeneration())
        assertEquals(messages, conversation.currentMessages)
        val archived = conversation.copy(compressedMessageNodeIds = setOf(conversation.messageNodes.last().id))
        assertEquals(listOf("first", "old", "one", "next", "two"), archived.pollingHistory(base.taskId).map { it.toText() })
        val large = reply("大".repeat(1197) + "🙂💡")
        val extended = conversation.copy(messageNodes = conversation.messageNodes + large.toMessageNode())
        val projected = extended.pollingHistory(base.taskId).drop(2)
        assertTrue(projected.sumOf { it.toText().length } <= 1200)
        assertEquals("大".repeat(1197) + "🙂…", projected.last().toText())
        assertEquals(large, extended.currentMessages.last())
    }

    @Test
    fun pollingKeepsOriginalConversationAndHistoryWithTemporaryTailInstructions() {
        val id = Uuid.random()
        val history = listOf(UIMessage.user("用户问题"))
        val request = PollingRequest(id, history, "阶段一完成")
        assertEquals(id, request.conversationId)
        assertEquals(history, request.messages.dropLast(1))
        assertFalse(request.messages.any { "阶段一完成" in it.toText() || "task_note" in it.toText() })
        assertTrue("阶段一完成" in request.runtimeUserContextPrompt)
        assertTrue("<task_note>" in request.runtimeUserContextPrompt)
        assertTrue("不要照抄发言原文" in request.runtimeUserContextPrompt)
        assertTrue("最新画面" in request.runtimeUserContextPrompt && "[PASS]" in request.runtimeUserContextPrompt)
        assertTrue("优先回应" in request.runtimeUserContextPrompt)
        assertTrue("直接作为聊天消息" in request.runtimeUserContextPrompt)
        assertTrue("无需审批的 MCP 工具" in request.runtimeUserContextPrompt)

        val urgentRequest = PollingRequest(id, history, null, hasUrgentUserInput = true)
        assertTrue("本轮包含待优先回应的用户发言" in urgentRequest.runtimeUserContextPrompt)

        val formatted = formatPollingMaterial(
            PollBatch(
                urgentParts = listOf(UIMessagePart.Text("用户弹幕：你怎么看")),
                normalParts = listOf(UIMessagePart.Image("data:image/png;base64,abc"), UIMessagePart.Text("字幕")),
            ),
            supportsImages = false,
        )
        assertEquals(4, formatted.size)
        assertTrue((formatted.first() as UIMessagePart.Text).text.contains("优先回应"))
        assertEquals("用户弹幕：你怎么看", (formatted[1] as UIMessagePart.Text).text)
        assertTrue((formatted[2] as UIMessagePart.Text).text.contains("最新画面"))
        assertEquals("字幕", (formatted[3] as UIMessagePart.Text).text)
    }

    @Test
    fun passAfterToolKeepsBilledStepsAndNotesWithoutImageOrProse() = runBlocking {
        val round = PollingRound()
        round.addUsage(TokenUsage(promptTokens = 100, cachedTokens = 72, completionTokens = 10, totalTokens = 110))
        val result = listOf(UIMessagePart.Text("已发送"), UIMessagePart.Image("data:image/png;base64,private"))
        assertSame(result, round.execute("send_comment", buildJsonObject { put("message", "hi") }) { result })
        round.addUsage(TokenUsage(promptTokens = 140, cachedTokens = 90, completionTokens = 4))
        round.complete("[PASS]\n<task_note>弹幕已发出</task_note>")
        assertTrue(round.hasRecord)
        val saved = round.appendTo(base)
        assertEquals(1, saved.passCount)
        assertEquals(1, saved.inferenceCount)
        assertEquals(1, saved.toolCallCount)
        assertEquals(240L, saved.promptTokens)
        assertEquals(162L, saved.cachedTokens)
        assertEquals(14L, saved.completionTokens)
        assertEquals(254L, saved.totalTokens)
        assertEquals(listOf("弹幕已发出"), saved.rollingNotes)
        val tool = saved.steps.single()
        assertEquals(McpTaskStepKind.TOOL, tool.kind)
        assertEquals("send_comment", tool.toolName)
        assertEquals("""{"message":"hi"}""", tool.argumentsJson)
        assertEquals("已发送", tool.outputText)
        assertNotNull(tool.trimNote)
        assertFalse("private" in saved.toString())
        assertFalse("task_note" in saved.toString())
    }

    @Test
    fun lateWritesCannotRecreateAnEndedOrDeletedCard() {
        val id = Uuid.random()
        val session = PollingSession(0)
        assertFalse(session.canUpdateCard(id, null))
        session.bind(id)
        assertTrue(session.canUpdateCard(id, null))
        assertFalse(session.canUpdateCard(Uuid.random(), base))
        assertFalse(session.canUpdateCard(id, base.copy(active = false)))
        session.cardSaved = true
        assertTrue(session.canUpdateCard(id, base))
        assertFalse(session.canUpdateCard(id, null))
        assertFalse(session.canUpdateCard(id, base.copy(active = false)))
        session.manuallyEnded = true
        assertFalse(session.canUpdateCard(id, base))
        assertFalse(session.canUpdateCard(Uuid.random(), null))
    }

    @Test
    fun pollingTailPreservesWholeLinesAndOtherContext() {
        val line = "段".repeat(1200)
        val request = PollingRequest(Uuid.random(), emptyList(), "旧".repeat(500) + "\n$line", otherContext = "通话与历史")
        assertTrue(request.runtimeUserContextPrompt.endsWith(line))
        assertFalse(request.runtimeUserContextPrompt.contains("旧旧"))
        assertTrue(request.runtimeUserContextPrompt.contains("通话与历史"))
    }

    @Test
    fun replyKeepsFullTextButNoToolPartsOrNote() = runBlocking {
        val text = "完整正文🙂\n".repeat(900).trim()
        val round = PollingRound()
        round.execute("search", buildJsonObject {}) { emptyList() }
        round.complete(text + "<task_note>" + "记".repeat(161) + "</task_note>")
        val reply = requireNotNull(round.replyMessage(base, Uuid.random()))
        assertEquals(text, reply.toText())
        assertTrue(reply.getTools().isEmpty())
        val source = reply.annotations.single() as me.rerere.ai.ui.UIMessageAnnotation.McpTaskReplySource
        assertEquals(1, source.toolCallCount)
        assertEquals(base.taskId, source.taskId)
        round.addUsage(TokenUsage(totalTokens = 9))
        val saved = round.appendTo(base)
        assertEquals("记".repeat(159) + "…", saved.rollingNotes.single())
        assertEquals(McpTaskStepKind.TOOL, saved.steps.single().kind)
        val stale = round.appendTo(base, safe = false)
        assertEquals(saved.steps, stale.steps)
        assertTrue(stale.rollingNotes.isEmpty())
        assertEquals(9L, stale.totalTokens)
        assertNull(PollingRound().apply { complete("[PASS]") }.replyMessage(base, Uuid.random()))
    }

    @Test
    fun toolPreviewUsesFirstNonblankStringAndOmitsMedia() = runBlocking {
        val round = PollingRound()
        for (key in listOf("text", "danmaku", "instruction")) {
            round.execute("send", buildJsonObject {
                put("text", " ")
                put("content", 1)
                put(key, "  hello\r\nworld ")
                put("query", "later")
            }) { emptyList() }
        }
        round.execute("send", buildJsonObject { put("message", "data:image/png;base64,abcd") }) { emptyList() }
        round.execute("send", buildJsonObject { put("query", "字".repeat(121)) }) { emptyList() }
        round.execute("send", buildJsonObject {}) { emptyList() }
        runCatching { round.execute("send", buildJsonObject {}) { error("unavailable") } }
        assertEquals(List(3) { "hello world" } + listOf("[已省略媒体数据]", "字".repeat(119) + "…", "成功", "失败"),
            round.appendTo(base).steps.map { it.summaryText })
    }

    @Test
    fun noteOnlyAndBilledPassAndSpeechAreDistinct() {
        val note = PollingRound().apply { complete("<task_note>第一阶段结束</task_note>") }
        assertTrue(note.hasRecord)
        assertEquals(listOf("第一阶段结束"), note.appendTo(base).rollingNotes)
        val pass = PollingRound().apply {
            addUsage(TokenUsage(totalTokens = 5))
            complete("[PASS]")
        }
        assertTrue(pass.hasRecord)
        assertTrue(pass.appendTo(base).steps.isEmpty())
        val speech = PollingRound().apply { complete("好了！<task_note>第二阶段结束</task_note>") }
        val saved = speech.appendTo(base)
        assertTrue(saved.steps.isEmpty())
        assertEquals("好了！", speech.replyMessage(base, Uuid.random())?.toText())
        val onlyText = PollingRound().apply { complete("无用量回执") }
        assertTrue(onlyText.hasRecord)
        assertEquals("无用量回执", onlyText.replyMessage(base, Uuid.random())?.toText())
        assertEquals(listOf("第二阶段结束"), saved.rollingNotes)
        assertEquals(0, saved.passCount)
    }

    @Test
    fun failedCallsAndLongLogsAreBoundedAndEmbeddedImageDataIsDropped() = runBlocking {
        val round = PollingRound()
        val args = buildJsonObject { put("x", "我".repeat(3000)) }
        assertTrue(runCatching { round.execute("test", args) { error("sensitive failure") } }.isFailure)
        round.execute("view", buildJsonObject { put("url", "data:image/jpeg;base64,private") }) {
            listOf(UIMessagePart.Text("data:image/png;base64,secret"))
        }
        round.execute("log", args) { listOf(UIMessagePart.Text("文".repeat(5000))) }
        val saved = round.appendTo(base)
        assertEquals(1, saved.failedToolCallCount)
        assertEquals(3, saved.toolCallCount)
        assertFalse(saved.steps.first().succeeded)
        assertEquals(2000, saved.steps.first().argumentsJson?.length)
        assertEquals(4000, saved.steps.last().outputText?.length)
        assertTrue(saved.steps.all { it.trimNote != null })
        assertTrue(listOf("sensitive", "private", "secret").none { it in saved.toString() })
    }
}
