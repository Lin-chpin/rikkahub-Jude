package me.rerere.rikkahub.data.ai.tools.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.NextTurnPreparation
import me.rerere.rikkahub.data.ai.tools.ToolCatalog
import me.rerere.rikkahub.data.datastore.McpToolLoadingPolicy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

class ToolRuntimeTest {
    private val schema = Json.parseToJsonElement(
        """{"type":"object","properties":{"id":{"type":"integer"}},"required":["id"],"oneOf":[{"properties":{"id":{"minimum":1}}},{"properties":{"id":{"maximum":1}}}]}"""
    ).jsonObject
    private val read = McpTool(name = "read", inputSchema = InputSchema.Obj(schema["properties"]!!.jsonObject, listOf("id")),
        validationSchema = schema)
    private val write = read.copy(name = "write", needsApproval = true)
    private val server = McpServerConfig.StreamableHTTPServer(commonOptions =
        McpCommonOptions(name = "Demo", tools = listOf(write, read), usageGuide = "Guide"))
    private val assistant = Assistant(mcpServers = setOf(server.id))
    private var executions = 0
    private val tools = buildMcpTools(listOf(server.id to write, server.id to read)) { _, _, _ ->
        executions++
        listOf(UIMessagePart.Text("success"))
    }
    private fun session(
        options: ToolRuntimeOptions = ToolRuntimeOptions(),
        policy: McpToolLoadingPolicy = McpToolLoadingPolicy.ALWAYS_ON_DEMAND,
        definitions: List<Tool> = tools,
    ) = ChatToolFactory.runtime(Settings(mcpServers = listOf(server), mcpToolLoadingPolicy = policy),
        assistant, definitions, options, ToolCatalog(), 0)

    private fun call(name: String, args: String = """{"id":2}""") =
        UIMessagePart.Tool("a", "mcp_call", """{"server":"demo","tool":"$name","arguments":$args}""")

    @Test fun invalidInputAndInspectionNeverAskOrDispatch() = runBlocking {
        val runtime = session()
        for (args in listOf("{}", """{"bad":1}""", """{"id":1}""", """{"id":2,"typo":0}""")) {
            val tool = call("write", args)
            assertFalse(args, runtime.requiresApproval(tool.toolName, tool.input))
            val result = runtime.execute(tool).single() as UIMessagePart.Text
            assertTrue(result.text.contains("oneOf"))
            assertTrue(result.text.contains("argument_parsing"))
        }
        assertTrue(runtime.execute(call("read").copy(input = "{")).toString().contains("argument_parsing"))
        val inspect = UIMessagePart.Tool("b", "mcp_inspect", """{"server":"demo","tool":"write"}""")
        assertTrue(runtime.execute(inspect).toString().contains("oneOf"))
        assertEquals(0, executions)
    }

    @Test fun unknownFormatDoesNotBypassTypeChecksOrDispatch() = runBlocking {
        val rules = Json.parseToJsonElement("""
            {"type":"object","properties":{
                "id":{"type":"integer"},"date":{"type":"string","format":"date"},
                "rows":{"type":"array","items":{"type":"object","required":["count"],
                    "properties":{"count":{"type":"integer"}}}}
            },"required":["id"]}
        """).jsonObject
        val configured = server.copy(commonOptions = server.commonOptions.copy(
            tools = server.commonOptions.tools.map { it.copy(validationSchema = rules) },
        ))
        val runtime = ChatToolFactory.runtime(
            Settings(mcpServers = listOf(configured), mcpToolLoadingPolicy = McpToolLoadingPolicy.ALWAYS_ON_DEMAND),
            assistant, tools, ToolRuntimeOptions(), ToolCatalog(), 0,
        )
        for (name in listOf("write", "read")) {
            for (args in listOf("""{"id":"bad"}""", """{"id":2,"rows":[{}]}""", """{"id":2,"rows":[{"count":false}]}""")) {
                val input = call(name, args)
                assertFalse(args, runtime.requiresApproval(input.toolName, input.input))
                val output = runtime.execute(input).single() as UIMessagePart.Text
                assertTrue(output.text.contains("argument_parsing"))
                assertTrue(output.text.contains("format"))
            }
        }
        assertEquals(0, executions)
        val valid = """{"id":2,"rows":[{"count":3}]}"""
        val pending = call("write", valid)
        assertTrue(runtime.requiresApproval(pending.toolName, pending.input))
        runtime.execute(runtime.pendingApproval(pending).copy(approvalState = ToolApprovalState.Approved), true)
        runtime.execute(call("read", valid))
        assertEquals(2, executions)
    }

    @Test fun automaticLargeCatalogUsesTheSameStableProxyAsOnDemand() = runBlocking {
        for (count in listOf(13, 41)) {
            val entries = listOf(read) + (1 until count).map { read.copy(name = "extra$it") }
            val configured = server.copy(commonOptions = server.commonOptions.copy(tools = entries))
            val definitions = buildMcpTools(entries.map { server.id to it }) { _, _, _ ->
                executions++
                listOf(UIMessagePart.Text("success"))
            }
            fun runtime(policy: McpToolLoadingPolicy) = ChatToolFactory.runtime(
                Settings(mcpServers = listOf(configured), mcpToolLoadingPolicy = policy),
                assistant, definitions, ToolRuntimeOptions(), ToolCatalog(), 0,
            )
            val auto = runtime(McpToolLoadingPolicy.AUTO)
            val menu = runtime(McpToolLoadingPolicy.ALWAYS_ON_DEMAND).stableMenu()
            assertTrue("extra1" in menu)
            assertEquals(menu, auto.stableMenu())
            val toolsBefore = auto.exposedTools()
            assertEquals(listOf("mcp_call", "mcp_inspect"), toolsBefore.map { it.name })
            val inspect = UIMessagePart.Tool("b", "mcp_inspect", """{"server":"demo","tool":"read"}""")
            assertTrue(auto.execute(inspect).toString().contains("oneOf"))
            auto.execute(call("read"))
            auto.prepare(true)
            assertEquals(toolsBefore, auto.exposedTools())
            assertEquals(menu, auto.stableMenu())
            assertEquals("", auto.dynamicPrompt())
        }
        assertEquals(2, executions)
    }

    @Test fun preparedMenusRespectExposureAndDisabledSteps() {
        val cache = NextTurnPreparation()
        val first = session().stableMenu(cache)
        assertTrue("mcp_call" in first)
        val next = session()
        assertSame(first, next.stableMenu(cache))
        assertEquals("", next.dynamicPrompt(cache))
        next.prepare(false)
        assertEquals("", next.stableMenu(cache))
        val native = session(policy = McpToolLoadingPolicy.AUTO)
        assertEquals("", native.stableMenu(cache))
        assertEquals(native.dynamicPrompt(), native.dynamicPrompt(cache))
        assertEquals(0, executions)
    }

    @Test fun menuUsesOnlyTheStableSectionAndStopsOnTheFinalStep() {
        val compact = session()
        assertTrue("mcp_call" in compact.stableMenu())
        assertEquals("", compact.dynamicPrompt())
        val auto = session(policy = McpToolLoadingPolicy.AUTO)
        assertEquals("", auto.stableMenu())
        assertTrue("Guide" in auto.dynamicPrompt())
        compact.prepare(false)
        assertEquals("", compact.stableMenu())
    }

    @Test fun currentEnvelopeResumesLegacyApprovalOnlyWithOriginalArguments() = runBlocking {
        val runtime = session()
        val old = call("write")
        val approved = runtime.pendingApproval(old).copy(approvalState = ToolApprovalState.Approved)
        val current = old.input.replace("arguments", "args")
        assertTrue(runtime.requiresApproval("mcp_call", current))
        runtime.execute(approved.copy(input = current.replace("2", "3")), true)
        assertEquals(0, executions)
        runtime.execute(approved.copy(input = current), true)
        assertEquals(1, executions)
    }

    @Test fun approvedArgumentsCannotBeSubstituted() = runBlocking {
        val runtime = session()
        val input = call("write")
        assertTrue(runtime.requiresApproval(input.toolName, input.input))
        assertEquals("Demo · write", runtime.describeForUi(input.toolName, input.input)?.name)
        val approved = runtime.pendingApproval(input).copy(approvalState = ToolApprovalState.Approved)
        runtime.execute(approved.copy(input = call("write", """{"id":3}""").input), true)
        assertEquals(0, executions)
        runtime.execute(approved, true)
        assertEquals(1, executions)
    }

    @Test fun backgroundFilteringPrecedesMenuAndCannotBeBypassedOnResume() = runBlocking {
        val live = session(ToolRuntimeOptions(ExecutionScope.HEARTBEAT_LIVE))
        assertTrue(live.systemPrompt().contains("read("))
        assertFalse(live.systemPrompt().contains("write("))
        live.execute(call("write"))
        val test = session(ToolRuntimeOptions(ExecutionScope.HEARTBEAT_READ_ONLY_TEST))
        assertTrue(test.exposedTools().isEmpty())
        test.execute(call("read"))
        test.execute(UIMessagePart.Tool("n", tools.last().name, """{"id":2}"""), true)
        assertEquals(0, executions)
        live.execute(call("read"))
        assertEquals(1, executions)
    }

    @Test fun pollingSharesTheCatalogButCannotDispatchForegroundOrListeningTools() = runBlocking {
        val options = ToolRuntimeOptions(ExecutionScope.MCP_POLLING, pollTarget = server.id.toString() to "read")
        val local = Tool("get_time_info", "time") { executions++; emptyList() }
        val definitions = tools + local
        val guarded = ChatToolFactory.pollingDefinitions(definitions, emptyList())
        for (policy in McpToolLoadingPolicy.entries) {
            val normal = session(policy = policy, definitions = definitions)
            val runtime = session(options, policy, guarded)
            normal.prepare(true)
            runtime.prepare(true)
            assertEquals(normal.exposedTools().map { it.name }, runtime.exposedTools().map { it.name })
            assertEquals(normal.systemPrompt(), runtime.systemPrompt())
            assertTrue(runtime.exposedTools().any { it.name == local.name })
            val blocked = listOf(call("read"), call("write"), UIMessagePart.Tool("l", local.name, "{}")) +
                tools.map { UIMessagePart.Tool("n", it.name, """{"id":2}""") }
            for (request in blocked) {
                assertFalse(runtime.requiresApproval(request.toolName, request.input))
                val result = runtime.execute(request.copy(approvalState = ToolApprovalState.Approved),
                    resuming = request.toolName.startsWith("mcp__"))
                assertTrue(result.toString().let { "permission" in it || "resolution" in it })
            }
        }
        assertEquals(0, executions)
    }

    @Test fun pollingUsesOnlyTheReauthorizedDelegate() = runBlocking {
        val options = ToolRuntimeOptions(ExecutionScope.MCP_POLLING, pollTarget = server.id.toString() to "listen")
        val delegates = ChatToolFactory.pollingTools(Settings(mcpServers = listOf(server)), assistant, options) { _, name, _ ->
            listOf(UIMessagePart.Text("background $name"))
        }
        val runtime = session(options, definitions = ChatToolFactory.pollingDefinitions(tools, delegates))
        assertTrue("background read" in runtime.execute(call("read")).toString())
        assertEquals(0, executions)
    }

    @Test fun endedCallAndFinalStepNeverDispatch() = runBlocking {
        val invite = Tool("request_voice_call", "", needsApproval = true) { executions++; emptyList() }
        val runtime = session(ToolRuntimeOptions(voiceEnded = true), definitions = tools + invite)
        assertFalse(runtime.requiresApproval(invite.name, "{}"))
        runtime.execute(UIMessagePart.Tool("a", invite.name, "{}").copy(approvalState = ToolApprovalState.Approved))
        runtime.prepare(false)
        assertTrue(runtime.exposedTools().isEmpty())
        assertTrue(runtime.systemPrompt().isBlank())
        runtime.execute(call("read"))
        assertEquals(0, executions)
    }

    @Test fun cancellationReachesCallerForBothNativeAndProxy() = runBlocking {
        for (policy in listOf(McpToolLoadingPolicy.ALWAYS_FULL, McpToolLoadingPolicy.ALWAYS_ON_DEMAND)) {
            val cancelled = CancellationException("cancelled")
            val runtime = session(ToolRuntimeOptions(beforeExecuteGuard = { throw cancelled }), policy)
            val call = if (policy == McpToolLoadingPolicy.ALWAYS_FULL)
                UIMessagePart.Tool("n", tools.last().name, """{"id":2}""") else call("read")
            assertSame(cancelled, runCatching { runtime.execute(call) }.exceptionOrNull())
        }
        assertEquals(0, executions)
    }

    @Test fun stableOrderAndSafeFailure() = runBlocking {
        for (policy in McpToolLoadingPolicy.entries) {
            val first = session(policy = policy)
            val second = session(policy = policy, definitions = tools.reversed())
            assertEquals(first.systemPrompt(), second.systemPrompt())
            assertEquals(first.exposedTools().map { it.name }, second.exposedTools().map { it.name })
        }
        val runtime = session(definitions = listOf(Tool("local", "") { throw SocketTimeoutException("private") }))
        val result = runtime.execute(UIMessagePart.Tool("id", "local", "{}")).toString()
        assertTrue("timeout" in result)
        assertFalse("private" in result)
    }
}
