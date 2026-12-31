package me.rerere.rikkahub.data.ai.tools.runtime

import me.rerere.rikkahub.data.ai.tools.ToolCatalogPlan

internal class ToolRegistry(descriptors: List<ToolDescriptor>) {
    val tools = descriptors.sortedWith(compareBy(
        { it.source.ordinal }, { it.mcpMeta?.serverName }, { it.mcpMeta?.serverId },
        { it.mcpMeta?.toolName ?: it.nativeName },
    ))
    private val byName = tools.associateBy { it.nativeName }

    init {
        require(tools.size == byName.size && tools.distinctBy { it.id }.size == tools.size)
    }

    operator fun get(name: String) = byName[name]

    companion object {
        fun from(plan: ToolCatalogPlan, options: ToolRuntimeOptions): ToolRegistry {
            val servers = plan.mcpTools.associate { it.serverId to it.serverName }
            val bases = servers.mapValues { (_, name) ->
                name.lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-').take(32).ifEmpty { "server" }
            }
            val counts = bases.values.groupingBy { it }.eachCount()
            // A suffixed slug exceeds the maximum base length, so it cannot shadow a literal name.
            val slugs = bases.mapValues { (id, base) -> if (counts[base] == 1) base else "$base-$id" }
            val local = plan.baseTools
                .map { ToolDescriptor(it, options = options) }
            val remote = plan.mcpTools.map { entry ->
                val config = entry.config
                val meta = McpMeta(entry.serverId, entry.serverName, slugs.getValue(entry.serverId),
                    config.name, entry.usageGuide, config.pinned, config.pollTool, config.reusableRead)
                val tool = entry.runtimeTool
                ToolDescriptor(if (config.needsApproval) tool.copy(needsApproval = true) else tool,
                    meta, config.validationSchema, options)
            }
            return ToolRegistry(local + remote)
        }
    }
}
