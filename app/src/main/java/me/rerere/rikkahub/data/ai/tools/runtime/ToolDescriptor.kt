package me.rerere.rikkahub.data.ai.tools.runtime

import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.*
import me.rerere.rikkahub.data.voice.CHAT_VOICE_REPLY_TOOL_NAME

enum class ExecutionScope { NORMAL, VOICE_CALL, HEARTBEAT_LIVE, HEARTBEAT_READ_ONLY_TEST, MCP_POLLING }
enum class ToolRisk { READ_ONLY, LOW_RISK_WRITE, AUTONOMOUS, HIGH_RISK }
internal enum class ToolSource { BUILT_IN, LOCAL, SEARCH, SKILL, MCP }

data class ToolRuntimeOptions(
    val scope: ExecutionScope = ExecutionScope.NORMAL,
    val beforeExecuteGuard: suspend () -> Unit = {},
    val readOnly: Set<String> = emptySet(),
    val lowRiskWrite: Set<String> = emptySet(),
    val autonomous: Set<String> = emptySet(),
    val pollTarget: Pair<String, String>? = null,
    val voiceEnded: Boolean = false,
    val unavailableInVoice: Set<String> = emptySet(),
)

internal data class McpMeta(
    val serverId: String, val serverName: String, val serverSlug: String, val toolName: String,
    val usageGuide: String, val pinned: Boolean, val pollTool: Boolean = false,
    val reusableRead: Boolean = false,
)

internal data class ToolCallContext(val scope: ExecutionScope, val callId: String)

internal class ToolDescriptor(
    val tool: Tool,
    val mcpMeta: McpMeta? = null,
    val validationSchema: JsonObject? = null,
    options: ToolRuntimeOptions = ToolRuntimeOptions(),
) {
    val nativeName = tool.name
    val source = when {
        mcpMeta != null -> ToolSource.MCP
        nativeName == "use_skill" -> ToolSource.SKILL
        nativeName in setOf("search_web", "scrape_web") -> ToolSource.SEARCH
        nativeName == "generate_image" -> ToolSource.BUILT_IN
        else -> ToolSource.LOCAL
    }
    val id = mcpMeta?.let { "mcp:${it.serverId}/${it.toolName}" } ?: "${source.name.lowercase()}:$nativeName"
    val risk = ToolPolicy.risk(tool, options)
    val needsApproval = tool.needsApproval
    val allowedScopes = ExecutionScope.entries.filterTo(mutableSetOf()) { scope ->
        ToolPolicy.allowed(tool, options.copy(scope = scope)) &&
            !(scope == ExecutionScope.MCP_POLLING && mcpMeta != null &&
                options.pollTarget == (mcpMeta.serverId to mcpMeta.toolName))
    }
    val inputSchema by lazy {
        val obj = tool.parameters() as? InputSchema.Obj
        buildJsonObject {
            put("type", "object")
            obj?.let { put("properties", it.properties) }
            obj?.required?.let { put("required", JsonArray(it.map(::JsonPrimitive))) }
        }
    }
    val execute: suspend (ToolCallContext, JsonObject) -> List<UIMessagePart> = { _, args -> tool.execute(args) }
}

object ToolPolicy {
    // Legacy user classifications cannot turn a mutating operation into a read-only probe.
    fun risk(tool: Tool, options: ToolRuntimeOptions): ToolRisk = when (tool.name) {
        "sentinel_observe", EMERGENT_MEMORY_TOOL_NAME, "memory_tool", "post_moment", "delete_moment",
        "post_anonymous_question", "delete_anonymous_question", REQUEST_VOICE_CALL_TOOL_NAME,
        "heartbeat_schedule", "usage_lock_control", "clipboard_tool", CHAT_VOICE_REPLY_TOOL_NAME,
        "generate_image", "ask_user" -> ToolRisk.AUTONOMOUS
        LOCAL_WEATHER_TOOL_NAME -> ToolRisk.READ_ONLY
        else -> when {
            tool.name.startsWith("mcp__") -> if (tool.needsApproval) ToolRisk.HIGH_RISK else ToolRisk.AUTONOMOUS
            tool.name in options.autonomous -> ToolRisk.AUTONOMOUS
            tool.name in options.readOnly -> ToolRisk.READ_ONLY
            tool.name in options.lowRiskWrite -> ToolRisk.LOW_RISK_WRITE
            else -> ToolRisk.HIGH_RISK
        }
    }

    fun allowed(tool: Tool, options: ToolRuntimeOptions): Boolean = when (tool.name) {
        SEARCH_CHAT_IMAGES, VIEW_CHAT_IMAGE -> options.scope == ExecutionScope.NORMAL
        else -> allowedInScope(tool, options)
    }

    private fun allowedInScope(tool: Tool, options: ToolRuntimeOptions): Boolean = when (options.scope) {
        ExecutionScope.NORMAL -> !options.voiceEnded || tool.name != REQUEST_VOICE_CALL_TOOL_NAME
        ExecutionScope.VOICE_CALL -> tool.name !in options.unavailableInVoice &&
            tool.name !in setOf("generate_image", CHAT_VOICE_REPLY_TOOL_NAME, REQUEST_VOICE_CALL_TOOL_NAME)
        ExecutionScope.HEARTBEAT_LIVE -> !tool.needsApproval || tool.name == REQUEST_VOICE_CALL_TOOL_NAME
        ExecutionScope.HEARTBEAT_READ_ONLY_TEST -> !tool.needsApproval && risk(tool, options) == ToolRisk.READ_ONLY
        ExecutionScope.MCP_POLLING -> !tool.needsApproval && tool.name.startsWith("mcp__")
    }
}
