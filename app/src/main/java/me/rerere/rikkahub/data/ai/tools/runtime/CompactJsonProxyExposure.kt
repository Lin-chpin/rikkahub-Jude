package me.rerere.rikkahub.data.ai.tools.runtime

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.McpParameterPriority
import me.rerere.rikkahub.data.ai.tools.runtime.ExposureResolution.Local
import me.rerere.rikkahub.data.ai.tools.runtime.ExposureResolution.Target

internal class CompactJsonProxyExposure(private val registry: ToolRegistry) : ToolExposureAdapter {
    private val native = NativeExposure(registry)
    private val servers = registry.tools.filter { it.mcpMeta != null }.groupBy { it.mcpMeta!!.serverSlug }

    override fun exposedTools(): List<Tool> = definitions

    private val definitions = buildList {
        registry.tools.filter { it.mcpMeta == null }.mapTo(this) { it.tool }
        if (servers.isNotEmpty()) {
            add(proxy(CALL, "调用工具，args 为 JSON 对象，无参传 {}。"))
            add(proxy(INSPECT, "查签名，指定 tool 查完整说明和 Schema。"))
        }
    }

    override fun systemPrompt(): String = prompt

    private val prompt by lazy {
        if (servers.isEmpty()) return@lazy ""
        val priority = McpParameterPriority()
        val base = buildString {
            appendLine("MCP 菜单（按 server 分组，方括号内为可选参数）")
            servers.values.forEach { appendServer(it, full = false, priority = priority) }
            append("参数明确时按原名直接用 mcp_call(server, tool, args)，不确定才用 mcp_inspect。")
            append("优先精确查询，按需全量或递归读取。结果足够就答复。写入成功后，除非用户要求或结果不明确，无需重复确认。")
        }
        priority.enrich(base)
    }

    override fun resolve(callName: String, rawArgs: JsonElement): ExposureResolution {
        if (callName != CALL && callName != INSPECT) {
            val result = native.resolve(callName, rawArgs)
            if (result is Target && result.descriptor.mcpMeta != null) {
                return Local("请通过 mcp_call 调用 MCP 工具。", "resolution")
            }
            return result
        }
        val args = rawArgs as? JsonObject ?: return invalid("参数必须是 JSON 对象。")
        val server = args.string("server") ?: return invalid("server 必须是非空字符串。")
        val tools = servers[server] ?: return Local("未知服务器，请使用菜单中的 server。", "resolution")
        if (callName == INSPECT && "tool" !in args) {
            if (args.size != 1) return invalid("mcp_inspect 仅接受 server 和可选的 tool。")
            return Local(buildString { appendServer(tools, full = true) }.trimEnd())
        }
        val name = args.string("tool") ?: return invalid("tool 必须是非空字符串。")
        val target = tools.singleOrNull { it.mcpMeta!!.toolName == name }
            ?: return Local("无法确定工具，请用 mcp_inspect 查看服务器的工具签名。", "resolution")
        if (callName == INSPECT) {
            if (args.size != 2) return invalid("mcp_inspect 仅接受 server 和可选的 tool。")
            return Local(buildString {
                appendLine(target.signature(full = true))
                appendLine(target.tool.description)
                append(target.schema)
            })
        }
        // 已保存的工具调用可能仍用旧字段。严格检查字段数，避免审批和执行选中不同参数。
        val arguments = args["args"] ?: args["arguments"]
        if (args.size != 3 || arguments !is JsonObject) {
            return invalid("mcp_call 仅接受 server、tool 和 args。args 必须是 JSON 对象，无参数传 {}。\n${target.schema}")
        }
        return Target(target, arguments)
    }

    private fun invalid(message: String) = Local(message, "argument_parsing")

    private fun JsonObject.string(key: String) =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content

    private fun StringBuilder.appendServer(
        tools: List<ToolDescriptor>, full: Boolean, priority: McpParameterPriority? = null,
    ) {
        val meta = tools.first().mcpMeta!!
        appendLine("server=${meta.serverSlug}（${meta.serverName}）")
        if (meta.usageGuide.isNotBlank()) appendLine(meta.usageGuide)
        for (descriptor in tools) {
            append(descriptor.signature(full, priority, length))
            val summary = descriptor.tool.description.trim().lineSequence().first().take(64)
            if (summary.isNotEmpty()) {
                append(" · ")
                if (!full) append(descriptor.readScope(summary))
                append(summary)
            }
            appendLine()
        }
    }

    private val ToolDescriptor.schema get() = validationSchema ?: inputSchema

    // 仅为描述和参数共同表明的读取范围加提示。此标记不授予只读权限，也不决定缓存策略。
    private fun ToolDescriptor.readScope(summary: String): String {
        val required = schema.requiredKeys()
        return when {
            required.isEmpty() && fullRead.containsMatchIn(summary) -> "【全量读取】"
            "path" in required && recursiveRead.containsMatchIn(summary) -> "【递归读取】"
            required.any { it == "names" || it == "ids" } && exactRead.containsMatchIn(summary) -> "【指定实体】"
            else -> ""
        }
    }

    private fun JsonObject.requiredKeys() = (get("required") as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.content }.toSortedSet()

    private fun ToolDescriptor.signature(
        full: Boolean, priority: McpParameterPriority? = null, offset: Int = 0,
    ): String {
        val meta = requireNotNull(mcpMeta)
        val properties = schema["properties"] as? JsonObject
        val required = schema.requiredKeys()
        fun type(key: String) = when (val value = (properties?.get(key) as? JsonObject)?.get("type")) {
            is JsonPrimitive -> value.content
            is JsonArray -> value.joinToString("|") { (it as? JsonPrimitive)?.content ?: "json" }
            else -> "json"
        }
        val fields = required.map { "$it:${type(it)}" }.toMutableList()
        if (full || meta.pinned) {
            for (key in (properties?.keys.orEmpty() - required).sorted()) {
                fields += if (full) "[$key:${type(key)}]" else "[$key]"
            }
        }
        val signature = fields.joinToString(",", "${meta.toolName}(", ")")
        if (!full && !meta.pinned && properties != null) {
            priority?.collect(offset + signature.length - 1, properties, required, proxy = true)
        }
        return signature
    }

    private fun proxy(name: String, description: String) = Tool(
        name = name,
        description = description,
        parameters = {
            val string = buildJsonObject { put("type", "string") }
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("server", string)
                    put("tool", string)
                    if (name == CALL) put("args", buildJsonObject { put("type", "object") })
                },
                required = if (name == CALL) listOf("server", "tool", "args") else listOf("server"),
            )
        },
        // Declarations must never dispatch directly, bypassing approval of the resolved target.
        execute = { error("Resolve the MCP proxy before execution.") },
    )

    private companion object {
        val fullRead = Regex(
            """^(?:(?:read|list|get|fetch|retrieve|returns?) (?:the )?(?:entire|whole|all|full) |(?:读取|列出|获取|返回)(?:全部|所有|完整))""",
            RegexOption.IGNORE_CASE,
        )
        val recursiveRead = Regex(
            """^(?:(?:get|list|read|returns?) (?:a |the )?recursive (?:tree|listing)|recursively (?:list|read)|递归(?:读取|列出|获取))""",
            RegexOption.IGNORE_CASE,
        )
        val exactRead = Regex(
            """^(?:(?:get|read|retrieve) (?:the )?(?:specific|specified) entities|(?:读取|获取)指定实体)""",
            RegexOption.IGNORE_CASE,
        )
        const val CALL = "mcp_call"
        const val INSPECT = "mcp_inspect"
    }
}
