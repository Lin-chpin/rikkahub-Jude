package me.rerere.rikkahub.personal.heartbeat

import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.REQUEST_VOICE_CALL_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.EMERGENT_MEMORY_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.LOCAL_WEATHER_TOOL_NAME

/**
 * Only incoming calls have a background approval and continuation path.
 */
class HeartbeatToolPolicy(private val config: HeartbeatConfig) {
    fun filter(
        availableTools: List<Tool>,
        mode: HeartbeatExecutionMode = HeartbeatExecutionMode.LIVE,
    ): List<Tool> {
        return availableTools.filter { tool ->
            if (mode == HeartbeatExecutionMode.LIVE) {
                !tool.needsApproval || tool.name == REQUEST_VOICE_CALL_TOOL_NAME
            } else {
                !tool.needsApproval && classify(tool) == HeartbeatToolRisk.READ_ONLY
            }
        }
    }

    fun classify(tool: Tool): HeartbeatToolRisk {
        if (tool.name == SentinelRun.NAME) return HeartbeatToolRisk.AUTONOMOUS
        if (tool.name == EMERGENT_MEMORY_TOOL_NAME || tool.name in WRITE_TOOLS) return HeartbeatToolRisk.AUTONOMOUS
        // The assistant's weather switch controls registration. Saved tool lists may predate heartbeat weather.
        if (tool.name == LOCAL_WEATHER_TOOL_NAME) return HeartbeatToolRisk.READ_ONLY
        if (tool.name.startsWith(MCP_TOOL_PREFIX)) {
            return if (tool.needsApproval) {
                HeartbeatToolRisk.HIGH_RISK
            } else {
                HeartbeatToolRisk.AUTONOMOUS
            }
        }
        if (tool.name in config.autonomousToolNames) {
            return HeartbeatToolRisk.AUTONOMOUS
        }
        if (tool.name in config.readOnlyToolNames) {
            return HeartbeatToolRisk.READ_ONLY
        }
        if (tool.name in config.lowRiskWriteToolNames) {
            return HeartbeatToolRisk.LOW_RISK_WRITE
        }
        return HeartbeatToolRisk.HIGH_RISK
    }

    private companion object {
        const val MCP_TOOL_PREFIX = "mcp__"
        val WRITE_TOOLS = setOf("memory_tool", "post_moment", "delete_moment", "post_anonymous_question",
            "delete_anonymous_question", "request_voice_call", "heartbeat_schedule", "usage_lock_control",
            "clipboard_tool", "text_to_speech", "generate_image", "ask_user")
    }
}

enum class HeartbeatToolRisk {
    READ_ONLY,
    LOW_RISK_WRITE,
    AUTONOMOUS,
    HIGH_RISK,
}
