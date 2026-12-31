package me.rerere.rikkahub.personal.heartbeat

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
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.runtime.ExecutionScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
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
    fun pollingKeepsOriginalConversationAndHistoryWithTemporaryTailInstructions() {
        val id = Uuid.random()
        val history = listOf(UIMessage.user("用户问题"))
        val request = PollingRequest(id, history, "阶段一完成")
        assertEquals(id, request.conversationId)
        assertEquals(history, request.messages.dropLast(1))
        assertFalse(request.messages.any { "阶段一完成" in it.toText() || "task_note" in it.toText() })
        assertTrue("阶段一完成" in request.runtimeUserContextPrompt)
        assertTrue("<task_note>" in request.runtimeUserContextPrompt)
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
