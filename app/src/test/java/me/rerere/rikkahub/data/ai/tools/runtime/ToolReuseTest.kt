package me.rerere.rikkahub.data.ai.tools.runtime

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.ToolCatalog
import me.rerere.rikkahub.data.datastore.McpToolLoadingPolicy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.*
import org.junit.Test

class ToolReuseTest {
    private var dispatched = 0
    private var guarded = 0
    private fun session(scope: ExecutionScope = ExecutionScope.NORMAL): ToolRuntimeSession {
        val read = McpTool(name = "read", reusableRead = true,
            description = "Read a stable file. ".repeat(10),
            validationSchema = Json.parseToJsonElement(
                """{"type":"object","properties":{"a":{"type":"integer"},"b":{"type":"string"}}}"""
            ).jsonObject)
        val tools = listOf(read, read.copy(name = "write", reusableRead = false),
            read.copy(name = "tick", pollTool = true), read.copy(name = "live", reusableRead = false))
        val server = McpServerConfig.StreamableHTTPServer(commonOptions = McpCommonOptions(name = "Demo", tools = tools))
        val definitions = buildMcpTools(tools.map { server.id to it }) { _, name, _ ->
            dispatched++
            listOf(UIMessagePart.Text("$name $dispatched"))
        }
        return ChatToolFactory.runtime(
            Settings(mcpServers = listOf(server), mcpToolLoadingPolicy = McpToolLoadingPolicy.ALWAYS_ON_DEMAND),
            Assistant(mcpServers = setOf(server.id)), definitions, ToolRuntimeOptions(scope, { guarded++ }), ToolCatalog(), 0,
        )
    }

    private fun call(id: String, name: String = "read", args: String = """{"a":2,"b":"x"}""") =
        UIMessagePart.Tool(id, "mcp_call", """{"server":"demo","tool":"$name","args":$args}""")

    @Test fun normalizedReadsRespectGuardsWritesAndVisibility() = runBlocking {
        val session = session()
        val first = call("1")
        val output = session.execute(first)
        assertTrue(output.toString().contains("read 1"))
        assertEquals(output, session.execute(call("2", args = """{"b":"x","a":2}""")))
        assertEquals(2, guarded)
        assertEquals(1, dispatched)
        val history = UIMessage.assistant("").copy(parts = listOf(first.copy(output = output)))
        session.retainVisibleResults(listOf(history))
        assertEquals(output, session.execute(call("3")))
        session.execute(call("4", args = """{"a":3}"""))
        assertEquals(2, dispatched)
        session.execute(call("5", "write"))
        session.execute(call("6", "write"))
        session.execute(call("7"))
        assertEquals(5, dispatched)
        session.retainVisibleResults(emptyList())
        session.execute(call("8"))
        session().execute(call("9"))
        assertEquals(7, dispatched)
    }

    @Test fun inspectionNeedsOriginalSchemaAndErrorsAlwaysIncludeIt() = runBlocking {
        val session = session()
        val inspect = UIMessagePart.Tool("1", "mcp_inspect", """{"server":"demo","tool":"read"}""")
        val full = session.execute(inspect)
        assertTrue(full.toString().contains("properties"))
        val history = UIMessage.assistant("").copy(parts = listOf(inspect.copy(output = full)))
        session.retainVisibleResults(listOf(history))
        val short = session.execute(inspect.copy(toolCallId = "2"))
        assertTrue(short.toString().length < full.toString().length)
        assertTrue(short.toString().contains("前面"))
        repeat(2) {
            val invalid = session.execute(call("bad$it", args = """{"a":"bad"}"""))
            assertTrue(invalid.toString().contains("properties"))
        }
        session.retainVisibleResults(emptyList())
        assertEquals(full, session.execute(inspect.copy(toolCallId = "3")))
        assertEquals(0, dispatched)
    }

    @Test fun pollingLiveAndBackgroundAreNeverReused() = runBlocking {
        val normal = session()
        val background = session(ExecutionScope.MCP_POLLING)
        repeat(2) {
            normal.execute(call("tick$it", "tick"))
            normal.execute(call("live$it", "live"))
            background.execute(call("background$it"))
        }
        assertEquals(6, dispatched)
    }

    @Test fun expiredFailedAndCrossServerReadsCannotBeReplayed() = runBlocking {
        var now = 0L
        val reuse = ToolReuse { now }
        val args = Json.parseToJsonElement("{}").jsonObject
        var count = 0
        suspend fun read(id: String, server: String) = reuse.read(call(id), server, args) {
            count++
            if (count == 1) error("transport")
            listOf(UIMessagePart.Text("data".repeat(50)))
        }
        assertTrue(runCatching { read("1", "a") }.isFailure)
        read("2", "a")
        assertTrue(read("3", "a").toString().contains("复用"))
        read("4", "b")
        now = 31_000_000_000L
        read("5", "a")
        assertEquals(4, count)
    }
}
