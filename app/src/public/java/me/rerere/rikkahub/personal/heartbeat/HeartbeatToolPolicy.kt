package me.rerere.rikkahub.personal.heartbeat

import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.runtime.ExecutionScope
import me.rerere.rikkahub.data.ai.tools.runtime.ToolPolicy
import me.rerere.rikkahub.data.ai.tools.runtime.ToolRisk
import me.rerere.rikkahub.data.ai.tools.runtime.ToolRuntimeOptions

typealias HeartbeatToolRisk = ToolRisk

class HeartbeatToolPolicy(private val config: HeartbeatConfig) {
    fun options(
        mode: HeartbeatExecutionMode,
        beforeExecuteGuard: suspend () -> Unit = {},
    ) = ToolRuntimeOptions(
        scope = if (mode == HeartbeatExecutionMode.LIVE) ExecutionScope.HEARTBEAT_LIVE
            else ExecutionScope.HEARTBEAT_READ_ONLY_TEST,
        beforeExecuteGuard = beforeExecuteGuard,
        readOnly = config.readOnlyToolNames,
        lowRiskWrite = config.lowRiskWriteToolNames,
        autonomous = config.autonomousToolNames,
    )

    fun filter(
        availableTools: List<Tool>,
        mode: HeartbeatExecutionMode = HeartbeatExecutionMode.LIVE,
    ): List<Tool> {
        val options = options(mode)
        return availableTools.filter { ToolPolicy.allowed(it, options) }
    }

    fun classify(tool: Tool): HeartbeatToolRisk = ToolPolicy.risk(tool, options(HeartbeatExecutionMode.LIVE))
}
