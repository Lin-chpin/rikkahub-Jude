package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.mcpToolName
import me.rerere.rikkahub.data.datastore.McpToolLoadingPolicy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.voice.CHAT_VOICE_REPLY_TOOL_NAME

internal enum class ToolCatalogTier {
    FULL_SCHEMA,
    COMPACT_INDEX,
    SERVER_SEARCH,
}

internal data class CatalogMcpTool(
    val document: ToolSearchDocument,
    val config: McpTool,
    val runtimeTool: Tool,
    val usageGuide: String,
) {
    val activationName: String get() = "${document.serverId}/${document.toolName}"
}

internal data class ToolCatalogPlan(
    val tier: ToolCatalogTier,
    val allTools: List<Tool>,
    val baseTools: List<Tool>,
    val mcpTools: List<CatalogMcpTool>,
    val residentMcpTools: List<CatalogMcpTool>,
    val deferredMcpTools: List<CatalogMcpTool>,
    val deferredBuiltInTools: List<Tool>,
    val toolByName: Map<String, Tool>,
) {
    val isDynamic: Boolean get() = tier != ToolCatalogTier.FULL_SCHEMA
}

class ToolCatalog {
    internal fun createPlan(
        settings: Settings,
        assistant: Assistant,
        allTools: List<Tool>,
        totalToolCount: Int,
        usageScores: Map<String, Double>,
    ): ToolCatalogPlan {
        val mcpTools = createMcpTools(settings, assistant, allTools)
        val mcpRuntimeNames = mcpTools.mapTo(mutableSetOf()) { it.runtimeTool.name }
        val deferredBuiltInTools = allTools.filter {
            settings.mcpToolLoadingPolicy == McpToolLoadingPolicy.ALWAYS_ON_DEMAND &&
                (it.name == CHAT_VOICE_REPLY_TOOL_NAME || it.name == EMERGENT_MEMORY_TOOL_NAME)
        }
        val deferredBuiltInNames = deferredBuiltInTools.mapTo(mutableSetOf()) { it.name }
        val baseTools = allTools.filter { it.name !in mcpRuntimeNames && it.name !in deferredBuiltInNames }
        val tier = tierFor(
            totalToolCount = totalToolCount,
            mcpToolCount = mcpTools.size,
            policy = settings.mcpToolLoadingPolicy,
            semanticSearchEnabled = settings.mcpToolSemanticConfig.enabled,
            hasDeferredBuiltInTools = deferredBuiltInTools.isNotEmpty(),
        )

        val frequent = mcpTools.asSequence()
            .filter { (usageScores[it.runtimeTool.name] ?: 0.0) > 0.0 }
            .sortedWith(
                compareByDescending<CatalogMcpTool> { usageScores[it.runtimeTool.name] ?: 0.0 }
                    .thenBy { it.document.serverId }
                    .thenBy { it.document.toolName },
            )
            .take(5)
            .toList()
        val residentNames = buildSet {
            mcpTools.filter { it.config.pinned }.forEach { add(it.runtimeTool.name) }
            frequent.forEach { add(it.runtimeTool.name) }
        }
        val resident = if (tier == ToolCatalogTier.FULL_SCHEMA) {
            mcpTools
        } else {
            mcpTools.filter { it.runtimeTool.name in residentNames }
        }
        val deferred = if (tier == ToolCatalogTier.FULL_SCHEMA) {
            emptyList()
        } else {
            mcpTools.filterNot { it.runtimeTool.name in residentNames }
        }

        return ToolCatalogPlan(
            tier = tier,
            allTools = allTools,
            baseTools = baseTools,
            mcpTools = mcpTools,
            residentMcpTools = resident,
            deferredMcpTools = deferred,
            deferredBuiltInTools = deferredBuiltInTools,
            toolByName = allTools.associateBy { it.name },
        )
    }

    internal fun createMcpTools(
        settings: Settings,
        assistant: Assistant,
        runtimeTools: List<Tool>,
    ): List<CatalogMcpTool> {
        val allowedServers = settings.mcpServers.filter {
            it.commonOptions.enable && it.id in assistant.mcpServers
        }
        val documents = ToolSearchIndex.documentsFor(allowedServers)
        val serversById = allowedServers.associateBy { it.id.toString() }
        val toolsByKey = allowedServers.flatMap { server ->
            server.commonOptions.tools.filter { it.enable }.map { tool ->
                (server.id.toString() to tool.name) to tool
            }
        }.toMap()
        val runtimeByName = runtimeTools.associateBy { it.name }

        return documents.mapNotNull { document ->
            val tool = toolsByKey[document.serverId to document.toolName] ?: return@mapNotNull null
            val runtime = runtimeByName[mcpToolName(
                serverId = kotlin.uuid.Uuid.parse(document.serverId),
                toolName = document.toolName,
            )] ?: return@mapNotNull null
            CatalogMcpTool(
                document = document,
                config = tool,
                runtimeTool = runtime,
                usageGuide = serversById[document.serverId]?.commonOptions?.usageGuide.orEmpty(),
            )
        }
    }

    internal fun dynamicPrompt(
        plan: ToolCatalogPlan,
        visibleMcpToolNames: Set<String>,
        deferredMcpTools: List<CatalogMcpTool>,
    ): String = buildString {
        when (plan.tier) {
            ToolCatalogTier.FULL_SCHEMA -> Unit
            ToolCatalogTier.COMPACT_INDEX -> {
                if (deferredMcpTools.isNotEmpty()) {
                    appendLine("MCP tool index. Schemas are loaded only after calling load_tools.")
                    deferredMcpTools.forEach { item ->
                        append("- ")
                        append(item.activationName)
                        append(" | ")
                        append(item.document.serverName)
                        append(" | ")
                        appendLine(item.document.description.compactSummary())
                    }
                    appendLine("Call load_tools with one or more exact serverId/toolName identifiers when a tool is needed.")
                }
            }

            ToolCatalogTier.SERVER_SEARCH -> {
                val servers = deferredMcpTools.groupBy { it.document.serverId }
                if (servers.isNotEmpty()) {
                    appendLine("MCP servers with deferred tools:")
                    servers.values.forEach { items ->
                        val first = items.first()
                        append("- ")
                        append(first.document.serverName)
                        append(" (server_name=")
                        append(first.document.serverName)
                        append("): ")
                        appendLine("${items.size} tools")
                    }
                    appendLine("Use search_tools to find and activate relevant tools. If search returns no results, use list_server_tools, then load_tools.")
                }
            }
        }

        plan.deferredBuiltInTools.filterNot { it.name in visibleMcpToolNames }.forEach { tool ->
            when (tool.name) {
                CHAT_VOICE_REPLY_TOOL_NAME -> appendLine("- ${tool.name}: Send a spoken voice message reply to the user (call load_tools with [\"${tool.name}\"] first to load its schema and voice performance instructions before sending a voice reply).")
                EMERGENT_MEMORY_TOOL_NAME -> appendLine("- ${tool.name}: Manage keyword-triggered emergent event memories in a Lorebook (for specific events/stories/agreements, separate from permanent traits in memory_tool; call load_tools with [\"${tool.name}\"] first to load its schema and writing rules).")
            }
        }

        val visibleServerIds = plan.mcpTools.asSequence()
            .filter { it.runtimeTool.name in visibleMcpToolNames }
            .map { it.document.serverId }
            .toSet()
        val guides = plan.mcpTools
            .filter { it.document.serverId in visibleServerIds }
            .distinctBy { it.document.serverId }
            .map { item -> item.document.serverName to item.usageGuide }
            .filter { it.second.isNotBlank() }
        if (guides.isNotEmpty()) {
            appendLine()
            appendLine("MCP server usage guides:")
            guides.forEach { (serverName, guide) ->
                appendLine("- $serverName: $guide")
            }
        }
    }.trim()

    companion object {
        internal fun tierFor(
            totalToolCount: Int,
            mcpToolCount: Int,
            policy: McpToolLoadingPolicy,
            semanticSearchEnabled: Boolean = false,
            hasDeferredBuiltInTools: Boolean = false,
        ): ToolCatalogTier {
            if (policy == McpToolLoadingPolicy.ALWAYS_FULL ||
                (mcpToolCount <= 0 && !hasDeferredBuiltInTools)
            ) {
                return ToolCatalogTier.FULL_SCHEMA
            }
            return when (policy) {
                McpToolLoadingPolicy.ALWAYS_FULL -> ToolCatalogTier.FULL_SCHEMA
                McpToolLoadingPolicy.ALWAYS_ON_DEMAND ->
                    if (semanticSearchEnabled || mcpToolCount > 40) ToolCatalogTier.SERVER_SEARCH else ToolCatalogTier.COMPACT_INDEX
                McpToolLoadingPolicy.AUTO -> when {
                    totalToolCount <= 12 || mcpToolCount <= 10 -> ToolCatalogTier.FULL_SCHEMA
                    totalToolCount <= 40 && !semanticSearchEnabled -> ToolCatalogTier.COMPACT_INDEX
                    else -> ToolCatalogTier.SERVER_SEARCH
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

        private fun String.compactSummary(maxLength: Int = 80): String =
            trim().replace(Regex("\\s+"), " ").take(maxLength)

    }
}
