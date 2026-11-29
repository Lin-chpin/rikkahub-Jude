package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

internal class DynamicToolSession(
    private val catalog: ToolCatalog,
    private val plan: ToolCatalogPlan,
    private val searchTools: suspend (String, Set<String>, Int) -> List<ToolSearchMatch>,
) {
    private val activatedNames = linkedSetOf<String>()
    private val mcpByRuntimeName = plan.mcpTools.associateBy { it.runtimeTool.name }
    private val mcpByDocumentId = plan.mcpTools.associateBy { it.document.documentId }
    private val metaTools = if (plan.isDynamic) createMetaTools() else emptyList()

    val activatedTools: List<Tool>
        get() = synchronized(activatedNames) {
            activatedNames.mapNotNull { plan.toolByName[it] }
        }

    fun toolsForStep(messages: List<UIMessage>): List<Tool> {
        val historicalNames = historicalToolNames(messages)

        if (!plan.isDynamic) return plan.allTools

        val names = linkedSetOf<String>()
        plan.baseTools.forEach { names += it.name }
        plan.residentMcpTools.forEach { names += it.runtimeTool.name }
        synchronized(activatedNames) { names.addAll(activatedNames) }
        historicalNames.filterTo(names) { it in plan.toolByName }
        metaTools.forEach { names += it.name }
        return names.mapNotNull(plan.toolByName::get) + metaTools
    }

    fun dynamicPrompt(messages: List<UIMessage>): String {
        val historicalNames = historicalToolNames(messages)
        val visibleNames = buildSet {
            plan.residentMcpTools.forEach { add(it.runtimeTool.name) }
            synchronized(activatedNames) { addAll(activatedNames) }
            historicalNames.forEach { add(it) }
        }
        val deferred = plan.deferredMcpTools.filterNot { it.runtimeTool.name in visibleNames }
        return catalog.dynamicPrompt(plan, visibleNames, deferred)
    }

    fun isMcpTool(toolName: String): Boolean = toolName in mcpByRuntimeName

    private fun createMetaTools(): List<Tool> = buildList {
        add(
            Tool(
                name = "load_tools",
                description = "Load one or more deferred MCP tool schemas for this request.",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("names", buildJsonObject {
                                put("type", "array")
                                put("items", buildJsonObject { put("type", "string") })
                                put("description", "Exact serverId/toolName identifiers from the MCP tool index.")
                            })
                        },
                        required = listOf("names"),
                    )
                },
                execute = { args ->
                    val requested = args.jsonObject["names"]?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        .orEmpty()
                    val loaded = activateRequested(requested)
                    listOf(
                        me.rerere.ai.ui.UIMessagePart.Text(
                            if (loaded.isEmpty()) {
                                "No matching MCP tools were loaded. Use an exact serverId/toolName identifier."
                            } else {
                                loaded.joinToString("\n") { it.activationSummary() }
                            },
                        ),
                    )
                },
            ),
        )

        if (plan.tier == ToolCatalogTier.SERVER_SEARCH) {
            add(
                Tool(
                    name = "search_tools",
                    description = "Search local MCP tool metadata. Matching tools are activated for the next model step.",
                    parameters = {
                        InputSchema.Obj(
                            properties = buildJsonObject {
                                put("query", buildJsonObject {
                                    put("type", "string")
                                    put("description", "Short description of the capability or data needed.")
                                })
                                put("server", buildJsonObject {
                                    put("type", "string")
                                    put("description", "Optional exact MCP server name.")
                                })
                                put("limit", buildJsonObject {
                                    put("type", "integer")
                                    put("description", "Maximum results, from 1 to 12.")
                                })
                            },
                            required = listOf("query"),
                        )
                    },
                    execute = { args ->
                        val query = args.jsonObject["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val server = args.jsonObject["server"]?.jsonPrimitive?.contentOrNull
                        val limit = args.jsonObject["limit"]?.jsonPrimitive?.intOrNull
                            ?.coerceIn(1, 12) ?: 6
                        val available = plan.mcpTools.filter { item ->
                            server.isNullOrBlank() ||
                                item.document.serverName.equals(server, ignoreCase = true) ||
                                item.document.serverId == server
                        }
                        val allowedIds = available.mapTo(mutableSetOf()) { it.document.documentId }
                        val matches = if (!server.isNullOrBlank() && available.isEmpty()) {
                            emptyList()
                        } else {
                            searchTools(query, allowedIds, limit)
                                .mapNotNull { match -> mcpByDocumentId[match.document.documentId] }
                        }
                        val activated = activateEntries(matches)
                        listOf(
                            me.rerere.ai.ui.UIMessagePart.Text(
                                if (activated.isEmpty()) {
                                    "No matching tools found. Use list_server_tools to inspect a server's tool names."
                                } else {
                                    activated.joinToString("\n") { it.activationSummary() }
                                },
                            ),
                        )
                    },
                ),
            )
            add(
                Tool(
                    name = "list_server_tools",
                    description = "List the names of tools exposed by an MCP server when search has no result.",
                    parameters = {
                        InputSchema.Obj(
                            properties = buildJsonObject {
                                put("server_name", buildJsonObject {
                                    put("type", "string")
                                    put("description", "Exact MCP server name.")
                                })
                            },
                            required = listOf("server_name"),
                        )
                    },
                    execute = { args ->
                        val serverName = args.jsonObject["server_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val listed = plan.mcpTools.filter {
                            it.document.serverName.equals(serverName, ignoreCase = true) ||
                                it.document.serverId == serverName
                        }
                        listOf(
                            me.rerere.ai.ui.UIMessagePart.Text(
                                if (listed.isEmpty()) {
                                    "No enabled tools were found for server '$serverName'."
                                } else {
                                    listed.joinToString("\n") {
                                        "- ${it.document.toolName} (load id: ${it.activationName})"
                                    }
                                },
                            ),
                        )
                    },
                ),
            )
        }
    }

    private fun activateRequested(names: Collection<String>): List<CatalogMcpTool> {
        val resolved = names.flatMap(::resolveName).distinctBy { it.runtimeTool.name }
        return activateEntries(resolved)
    }

    private fun activateEntries(entries: Collection<CatalogMcpTool>): List<CatalogMcpTool> {
        synchronized(activatedNames) {
            entries.forEach { activatedNames += it.runtimeTool.name }
            return entries
                .distinctBy { it.runtimeTool.name }
                .sortedBy { activationOrder(it.runtimeTool.name) }
        }
    }

    private fun resolveName(requestedName: String): List<CatalogMcpTool> {
        val exact = plan.mcpTools.filter {
            requestedName == it.activationName ||
                requestedName == it.runtimeTool.name ||
                requestedName == "${it.document.serverName}/${it.document.toolName}"
        }
        if (exact.isNotEmpty()) return exact
        val byToolName = plan.mcpTools.filter { it.document.toolName == requestedName }
        return byToolName.takeIf { it.size == 1 }.orEmpty()
    }

    private fun activationOrder(toolName: String): Int =
        synchronized(activatedNames) { activatedNames.indexOf(toolName) }

    private fun CatalogMcpTool.activationSummary(): String = buildString {
        append(activationName)
        append(": ")
        append(document.description.takeIf { it.isNotBlank() } ?: "No description provided.")
        val schema = config.inputSchema as? InputSchema.Obj
        val properties = schema?.properties?.entries.orEmpty()
        if (properties.isNotEmpty()) {
            appendLine()
            append("Parameters: ")
            append(properties.joinToString(", ") { (name, _) ->
                if (schema?.required?.contains(name) == true) "$name (required)" else name
            })
        }
        appendLine()
        append("This MCP tool schema is available in the next model step.")
    }

    companion object {
        internal fun historicalToolNames(messages: List<UIMessage>): List<String> =
            buildList {
                messages.forEach { message ->
                    message.parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Tool -> add(part.toolName)
                            is UIMessagePart.ToolCall -> add(part.toolName)
                            else -> Unit
                        }
                    }
                }
            }.distinct()
    }
}
