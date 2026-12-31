package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.mcpToolName
import me.rerere.rikkahub.data.datastore.McpToolLoadingPolicy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant

internal enum class ToolCatalogTier {
    FULL_SCHEMA,
    COMPACT_PROXY,
}

internal data class CatalogMcpTool(
    val serverId: String,
    val serverName: String,
    val config: McpTool,
    val runtimeTool: Tool,
    val usageGuide: String,
)

internal data class ToolCatalogPlan(
    val tier: ToolCatalogTier,
    val baseTools: List<Tool>,
    val mcpTools: List<CatalogMcpTool>,
)

class ToolCatalog {
    internal fun createPlan(
        settings: Settings,
        assistant: Assistant,
        allTools: List<Tool>,
        totalToolCount: Int,
    ): ToolCatalogPlan {
        val runtimeByName = allTools.associateBy { it.name }
        val mcpTools = settings.mcpServers.asSequence()
            .filter { it.commonOptions.enable && it.id in assistant.mcpServers }
            .flatMap { server ->
                val options = server.commonOptions
                options.tools.asSequence().filter { it.enable }.mapNotNull { tool ->
                    val name = mcpToolName(serverId = server.id, toolName = tool.name)
                    val runtime = runtimeByName[name] ?: return@mapNotNull null
                    CatalogMcpTool(server.id.toString(), options.name, tool, runtime, options.usageGuide.orEmpty())
                }
            }
            .distinctBy { it.runtimeTool.name }
            .sortedWith(compareBy({ it.serverName }, { it.serverId }, { it.config.name }))
            .toList()
        return ToolCatalogPlan(
            tier = tierFor(totalToolCount, mcpTools.size, settings.mcpToolLoadingPolicy),
            // Historical MCP aliases must never be exposed as local tools.
            baseTools = allTools.filterNot { it.name.startsWith("mcp__") },
            mcpTools = mcpTools,
        )
    }

    companion object {
        internal fun tierFor(
            totalToolCount: Int,
            mcpToolCount: Int,
            policy: McpToolLoadingPolicy,
        ): ToolCatalogTier {
            if (mcpToolCount == 0) return ToolCatalogTier.FULL_SCHEMA
            return when (policy) {
                McpToolLoadingPolicy.ALWAYS_FULL -> ToolCatalogTier.FULL_SCHEMA
                McpToolLoadingPolicy.ALWAYS_ON_DEMAND -> ToolCatalogTier.COMPACT_PROXY
                McpToolLoadingPolicy.AUTO -> if (totalToolCount <= 12 || mcpToolCount <= 10) {
                    ToolCatalogTier.FULL_SCHEMA
                } else {
                    ToolCatalogTier.COMPACT_PROXY
                }
            }
        }

        internal fun assembleChatTools(
            imageGenerationTool: Tool,
            searchTools: Collection<Tool>,
            configuredLocalTools: List<Tool>,
            allowedLocalNames: Set<String>,
            skillTools: List<Tool>,
            mcpTools: List<Tool>,
            voiceCallActive: Boolean,
        ): List<Tool> = buildList {
            add(if (voiceCallActive) imageGenerationTool.disabledForActiveVoiceCall() else imageGenerationTool)
            addAll(searchTools)
            addAll(configuredLocalTools.map { tool ->
                if (voiceCallActive && tool.name !in allowedLocalNames) {
                    tool.disabledForActiveVoiceCall()
                } else {
                    tool
                }
            })
            addAll(skillTools)
            addAll(mcpTools.distinctBy { it.name })
        }

        private fun Tool.disabledForActiveVoiceCall(): Tool = copy(
            needsApproval = false,
            execute = { error("Tool unavailable during an active voice call") },
        )
    }
}
