package me.rerere.rikkahub.personal.heartbeat

import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.LOCAL_WEATHER_TOOL_DESCRIPTION
import me.rerere.rikkahub.data.ai.tools.LOCAL_WEATHER_TOOL_NAME

/**
 * Filters tools before request construction. Execution-time approval is not the primary guard:
 * tools that are absent here are never disclosed to the heartbeat model.
 */
class HeartbeatToolPolicy(private val config: HeartbeatConfig) {
    fun filter(
        availableTools: List<Tool>,
        mode: HeartbeatExecutionMode = HeartbeatExecutionMode.LIVE,
    ): List<Tool> =
        availableTools.mapNotNull { tool ->
            val risk = classify(tool)
            if (mode == HeartbeatExecutionMode.READ_ONLY_TEST && risk != HeartbeatToolRisk.READ_ONLY) {
                return@mapNotNull null
            }
            when (risk) {
                HeartbeatToolRisk.READ_ONLY,
                HeartbeatToolRisk.AUTONOMOUS -> tool.copy(
                    needsApproval = false,
                    description = if (tool.name == LOCAL_WEATHER_TOOL_NAME) {
                        "$LOCAL_WEATHER_TOOL_DESCRIPTION Use it when weather is relevant to the heartbeat instructions."
                    } else {
                        tool.description
                    },
                )

                HeartbeatToolRisk.LOW_RISK_WRITE -> {
                    tool.copy(needsApproval = false).takeIf { config.allowLowRiskWrites }
                }
                HeartbeatToolRisk.HIGH_RISK -> null
            }
        }

    fun classify(tool: Tool): HeartbeatToolRisk {
        if (tool.name == SentinelRun.NAME && config.enabled && config.sentinel.enabled) return HeartbeatToolRisk.AUTONOMOUS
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
    }
}

enum class HeartbeatToolRisk {
    READ_ONLY,
    LOW_RISK_WRITE,
    AUTONOMOUS,
    HIGH_RISK,
}
