package me.rerere.rikkahub.data.ai.tools.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.runtime.ExposureResolution.Local
import me.rerere.rikkahub.data.ai.tools.runtime.ExposureResolution.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactJsonProxyExposureTest {
    private val builtin = ToolDescriptor(tool("clock"))
    private val send = entry("cinema", "send")
    private val pinned = entry("cinema", "preview", pinned = true)
    private val other = entry("studio", "send")
    private val exposure = CompactJsonProxyExposure(ToolRegistry(listOf(builtin, send, pinned, other)))

    @Test
    fun emptyCatalogKeepsNativeToolsOnly() {
        val local = CompactJsonProxyExposure(ToolRegistry(listOf(builtin)))
        assertEquals(listOf("clock"), local.exposedTools().map { it.name })
        assertEquals("", local.systemPrompt())
        val result = local.resolve("clock", JsonObject(emptyMap())) as Target
        assertSame(builtin, result.descriptor)
    }

    @Test
    fun onlyProxyDeclarationsAreAddedAndMenuRemainsCompact() {
        val tools = exposure.exposedTools().associateBy { it.name }
        assertEquals(setOf("clock", "mcp_call", "mcp_inspect"), tools.keys)
        val call = tools.getValue("mcp_call").parameters() as InputSchema.Obj
        val inspect = tools.getValue("mcp_inspect").parameters() as InputSchema.Obj
        assertEquals(listOf("server", "tool", "args"), call.required)
        assertEquals("""{"type":"object"}""", call.properties["args"].toString())
        assertEquals(setOf("server", "tool", "args"), call.properties.keys)
        assertEquals(listOf("server"), inspect.required)
        assertEquals(setOf("server", "tool"), inspect.properties.keys)

        val prompt = exposure.systemPrompt()
        assertTrue(prompt.contains("在放映期间使用\n保留此行"))
        assertTrue(prompt.contains("send(text:string)"))
        assertTrue(prompt.contains("preview(text:string,[color])"))
        assertFalse(prompt.contains("完整说明第二行"))
        assertFalse(prompt.contains("enum"))
        assertFalse(prompt.contains("mcp_cli"))
        assertTrue(prompt.contains("mcp_call(server, tool, args)"))
        assertTrue(prompt.contains("优先精确查询"))
        assertTrue(prompt.contains("结果足够就答复"))
        assertTrue(prompt.contains("除非用户要求或结果不明确"))
        assertEquals(prompt, exposure.systemPrompt())
    }

    @Test
    fun inspectListsAllParametersOrReturnsFullSchemaWithoutDispatch() {
        val menu = local("""{"server":"cinema"}""")
        assertNull(menu.stage)
        assertTrue(menu.text.contains("send(text:string,[color:string])"))
        assertTrue(menu.text.contains("preview(text:string,[color:string])"))
        assertFalse(menu.text.contains("studio"))
        val detail = local("""{"server":"cinema","tool":"send"}""")
        assertNull(detail.stage)
        assertTrue(detail.text.contains("完整说明第二行"))
        assertTrue(detail.text.contains((send.validationSchema ?: send.inputSchema).toString()))
    }

    @Test
    fun resolvesExactServerAndPassesThroughUnmodifiedNestedObject() {
        val args = Json.parseToJsonElement(
            """{"server":"studio","tool":"send","arguments":{"text":"a b","nested":[1,null,{"x":true}]}}"""
        ).jsonObject
        val target = exposure.resolve("mcp_call", args) as Target
        assertSame(other, target.descriptor)
        assertSame(args["arguments"], target.arguments)
        val current = JsonObject(args.toMutableMap().apply { put("args", remove("arguments")!!) })
        val resolved = exposure.resolve("mcp_call", current) as Target
        assertSame(target.descriptor, resolved.descriptor)
        assertSame(target.arguments, resolved.arguments)
        assertTrue(exposure.resolve(send.nativeName, args) is Local)
        assertTrue(exposure.resolve("clock", JsonObject(emptyMap())) is Target)
    }

    @Test
    fun rejectsInvalidEnvelopeAndReturnsSchemaForKnownTarget() {
        for (args in listOf(
            """{"server":"cinema","tool":"send"}""",
            """{"server":"cinema","tool":"send","args":{},"arguments":{}}""",
            """{"server":"cinema","tool":"send","args":null,"arguments":{}}""",
            """{"server":"cinema","tool":"send","args":"{}"}""",
            """{"server":"cinema","tool":"send","args":[]}""",
            """{"server":"cinema","tool":"send","arguments":"{}"}""",
            """{"server":"cinema","tool":"send","arguments":[]}""",
            """{"server":"cinema","tool":"send","arguments":{},"extra":1}""",
        )) {
            val result = local(args, "mcp_call")
            assertEquals("argument_parsing", result.stage)
            assertTrue(result.text.contains((send.validationSchema ?: send.inputSchema).toString()))
        }
        for (args in listOf(
            "[]", """{"server":1}""", """{"server":"cinema","tool":null}""",
            """{"server":"cinema","tool":false}""", """{"server":"cinema","arguments":{}}""",
            """{"server":"cinema","tool":"send","extra":1}""",
        )) {
            assertEquals("argument_parsing", local(args).stage)
        }
        assertEquals("resolution", local("""{"server":"unknown"}""").stage)
        assertEquals("resolution", local("""{"server":"studio","tool":"preview"}""").stage)
    }

    @Test
    fun proxyPrioritizesCountsWithoutChangingInspectOrDispatch() {
        fun descriptor(name: String, required: String) = ToolDescriptor(
            tool("mcp__git__$name"), McpMeta("git", "git", "git", name, "", false),
            validationSchema = Json.parseToJsonElement(
                """{"properties":{"path":{"type":"string"},"max_count":{"type":"integer","default":10},
                    "debug":{"type":"boolean"}},"required":[$required]}"""
            ).jsonObject,
        )
        val log = descriptor("log", "\"path\"")
        val recent = descriptor("recent", "")
        val proxy = CompactJsonProxyExposure(ToolRegistry(listOf(log, recent, send, pinned)))
        val prompt = proxy.systemPrompt()
        assertTrue(prompt.contains("log(path:string,[max_count:integer=10])"))
        assertTrue(prompt.contains("recent([max_count:integer=10])"))
        assertFalse(prompt.contains("debug"))
        val help = proxy.resolve("mcp_inspect", Json.parseToJsonElement("""{"server":"git"}""")) as Local
        assertTrue(help.text.contains("[debug:boolean]"))
        val call = proxy.resolve("mcp_call", Json.parseToJsonElement(
            """{"server":"git","tool":"log","arguments":{"path":"/demo","max_count":2}}"""
        )) as Target
        assertSame(log, call.descriptor)
        assertEquals("2", call.arguments.jsonObject["max_count"].toString())
    }

    @Test
    fun scopeHintsRequireMatchingDescriptionsAndParameters() {
        fun descriptor(name: String, description: String, required: String = "") = ToolDescriptor(
            tool("mcp__demo__$name").copy(description = description),
            McpMeta("demo", "demo", "demo", name, "", false),
            validationSchema = Json.parseToJsonElement(
                """{"properties":{"path":{"type":"string"},"names":{"type":"array"}},"required":[$required]}"""
            ).jsonObject,
        )
        val tools = listOf(
            descriptor("graph", "Read the entire knowledge graph"),
            descriptor("tree", "Get a recursive tree view of files", "\"path\""),
            descriptor("nodes", "Retrieve specific entities by their exact names", "\"names\""),
            descriptor("read_graph", "Write a record"),
            descriptor("partial", "Read all matching records", "\"names\""),
            descriptor("simple", "List the files directly inside a path", "\"path\""),
        )
        val proxy = CompactJsonProxyExposure(ToolRegistry(tools))
        val prompt = proxy.systemPrompt()
        assertTrue(prompt.contains("graph() · 【全量读取】"))
        assertTrue(prompt.contains("tree(path:string) · 【递归读取】"))
        assertTrue(prompt.contains("nodes(names:array) · 【指定实体】"))
        assertTrue(prompt.contains("read_graph() · Write"))
        assertTrue(prompt.contains("partial(names:array) · Read"))
        assertTrue(prompt.contains("simple(path:string) · List"))
        val help = proxy.resolve("mcp_inspect", Json.parseToJsonElement("""{"server":"demo"}""")) as Local
        assertFalse(help.text.contains("【"))
    }

    private fun local(args: String, name: String = "mcp_inspect") =
        exposure.resolve(name, Json.parseToJsonElement(args)) as Local

    private fun entry(server: String, name: String, pinned: Boolean = false) = ToolDescriptor(
        tool("mcp__${server}__$name"),
        McpMeta(server, server, server, name, "在放映期间使用\n保留此行", pinned),
    )

    private fun tool(name: String) = Tool(
        name = name,
        description = "发送弹幕\n完整说明第二行",
        parameters = {
            InputSchema.Obj(
                properties = Json.parseToJsonElement(
                    """{"text":{"type":"string"},"color":{"type":"string","enum":["red","blue"]}}"""
                ).jsonObject,
                required = listOf("text"),
            )
        },
        execute = { error("Exposure must not execute tools") },
    )
}
