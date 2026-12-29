package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

private const val SEARCH_SCHEMA_BUDGET_BYTES = 8 * 1024
private const val PRELOAD_LIMIT = 2
private const val PRELOAD_TIMEOUT_MS = 250L

internal class DynamicToolSession(
    private val catalog: ToolCatalog,
    private val plan: ToolCatalogPlan,
    private val searchTools: suspend (String, Set<String>, Int) -> List<ToolSearchMatch>,
) {
    private val activatedNames = linkedSetOf<String>()
    private val mcpByRuntimeName = plan.mcpTools.associateBy { it.runtimeTool.name }
    private val mcpByDocumentId = plan.mcpTools.associateBy { it.document.documentId }
    private val residentNames = plan.residentMcpTools.mapTo(mutableSetOf()) { it.runtimeTool.name }
    private val deferredBuiltInNames = plan.deferredBuiltInTools.mapTo(mutableSetOf()) { it.name }
    private val metaTools = if (plan.isDynamic) createMetaTools() else emptyList()

    val activatedTools: List<Tool>
        get() = synchronized(activatedNames) {
            activatedNames.mapNotNull { plan.toolByName[it] }
        }

    @Suppress("DEPRECATION")
    suspend fun preloadForFirstRequest(
        messages: List<UIMessage>,
        searchLocal: suspend (String, List<ToolSearchDocument>, Int) -> List<ToolSearchMatch>,
    ) {
        if (plan.deferredMcpTools.isEmpty()) return
        val user = messages.lastOrNull()?.takeIf { it.role == MessageRole.USER } ?: return
        if (user.parts.any { it is UIMessagePart.ToolResult }) return
        val query = user.parts.filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }.trim().take(512)
        if (query.isBlank()) return

        val historical = visibleHistoricalToolNames(messages).toSet()
        val candidates = plan.deferredMcpTools.filterNot { it.runtimeTool.name in historical }
        if (candidates.isEmpty()) return
        val selected = try {
            withTimeoutOrNull(PRELOAD_TIMEOUT_MS) {
                val exact = resolveName(query, plan.mcpTools).singleOrNull()
                val matches = if (exact != null) {
                    listOf(exact).filter { it in candidates }
                } else {
                    val allowed = candidates.associateBy { it.document.documentId }
                    searchLocal(query, candidates.map { it.document }, PRELOAD_LIMIT)
                        .mapNotNull { allowed[it.document.documentId] }
                        .distinctBy { it.runtimeTool.name }
                        .take(PRELOAD_LIMIT)
                }
                // Speculative loads may miss. Reserve the oversized-first-result exception for explicit searches.
                fitSearchMatches(matches, allowOversizedFirst = false)
            }.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Discovery is optional. The model can still use the original directory or search tools.
            emptyList()
        }
        currentCoroutineContext().ensureActive()
        activateEntries(selected)
    }

    fun toolsForStep(messages: List<UIMessage>): List<Tool> {
        val historicalNames = visibleHistoricalToolNames(messages)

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
        val historicalNames = visibleHistoricalToolNames(messages)
        val visibleNames = buildSet {
            plan.residentMcpTools.forEach { add(it.runtimeTool.name) }
            synchronized(activatedNames) { addAll(activatedNames) }
            historicalNames.forEach { add(it) }
        }
        val deferred = plan.deferredMcpTools.filterNot { it.runtimeTool.name in visibleNames }
        return catalog.dynamicPrompt(plan, visibleNames, deferred)
    }

    fun isMcpTool(toolName: String): Boolean = toolName in mcpByRuntimeName

    @Suppress("DEPRECATION")
    private fun visibleHistoricalToolNames(messages: List<UIMessage>): List<String> {
        if (deferredBuiltInNames.isEmpty()) return historicalToolNames(messages)
        // Completed calls must not make deferred built-in schemas resident in later turns.
        // Only a pending call in this turn can restore one without explicit load_tools activation.
        val turnStart = messages.indexOfLast { message ->
            message.role == MessageRole.USER && message.parts.none { it is UIMessagePart.ToolResult }
        }
        val turnParts = messages.drop(turnStart + 1).flatMap { it.parts }
        val completedIds = turnParts.filterIsInstance<UIMessagePart.ToolResult>()
            .mapTo(mutableSetOf()) { it.toolCallId }
        val pendingNames = turnParts.mapNotNull { part ->
            when (part) {
                is UIMessagePart.Tool -> part.toolName.takeIf { !part.isExecuted && part.toolCallId !in completedIds }
                is UIMessagePart.ToolCall -> part.toolName.takeIf { part.toolCallId !in completedIds }
                else -> null
            }
        }.toSet()
        return historicalToolNames(messages).filter { it !in deferredBuiltInNames || it in pendingNames }
    }

    private fun createMetaTools(): List<Tool> = buildList {
        add(
            Tool(
                name = "load_tools",
                description = if (deferredBuiltInNames.isEmpty()) {
                    "Load one or more deferred MCP tool schemas for this request."
                } else {
                    "Load one or more deferred tool schemas for this request."
                },
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("names", buildJsonObject {
                                put("type", "array")
                                put("items", buildJsonObject { put("type", "string") })
                                put("description", if (deferredBuiltInNames.isEmpty()) {
                                    "Exact serverId/toolName identifiers from the MCP tool index."
                                } else {
                                    "Exact serverId/toolName identifiers or built-in tool names from the tool index."
                                })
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
                                if (deferredBuiltInNames.isEmpty()) {
                                    "No matching MCP tools were loaded. Use an exact serverId/toolName identifier."
                                } else {
                                    "No matching tools were loaded. Use an exact serverId/toolName identifier or built-in tool name."
                                }
                            } else {
                                "Available in the next model step: ${loaded.joinToString(", ") { it.name }}" +
                                    if (loaded.any { it.name in deferredBuiltInNames }) ". Call the loaded tool to continue." else ""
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
                        val exact = resolveName(query.trim(), available).singleOrNull()
                        val matches = when {
                            exact != null -> listOf(exact)
                            query.isBlank() || available.isEmpty() -> emptyList()
                            else -> searchTools(query, allowedIds, limit)
                                .mapNotNull { match ->
                                    val documentId = match.document.documentId
                                    mcpByDocumentId[documentId]?.takeIf { documentId in allowedIds }
                                }
                                .distinctBy { it.runtimeTool.name }
                        }
                        val activated = activateEntries(matches, limitSchemaSize = true)
                        listOf(
                            me.rerere.ai.ui.UIMessagePart.Text(
                                if (activated.isEmpty()) {
                                    "No matching tools found. Use list_server_tools to inspect a server's tool names."
                                } else {
                                    loadedToolsSummary(activated, matchesOmitted = activated.size < matches.size)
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

    private fun activateRequested(names: Collection<String>): List<Tool> = synchronized(activatedNames) {
        val resolved = names.flatMap { name ->
            val builtIn = plan.deferredBuiltInTools.firstOrNull { it.name == name }
            if (builtIn != null) listOf(builtIn) else resolveName(name, plan.mcpTools).map { it.runtimeTool }
        }.distinctBy { it.name }
        resolved.forEach { activatedNames += it.name }
        resolved.sortedBy { activatedNames.indexOf(it.name) }
    }

    private fun activateEntries(
        entries: List<CatalogMcpTool>,
        limitSchemaSize: Boolean = false,
    ): List<CatalogMcpTool> = synchronized(activatedNames) {
        val loaded = if (limitSchemaSize) fitSearchMatches(entries) else entries
        loaded.forEach { activatedNames += it.runtimeTool.name }
        loaded.sortedBy { activatedNames.indexOf(it.runtimeTool.name) }
    }

    private fun fitSearchMatches(
        entries: List<CatalogMcpTool>,
        allowOversizedFirst: Boolean = true,
    ): List<CatalogMcpTool> = buildList {
        var remaining = SEARCH_SCHEMA_BUDGET_BYTES
        var addedSchema = false
        for (entry in entries) {
            val tool = entry.runtimeTool
            if (tool.name !in activatedNames && tool.name !in residentNames) {
                val size = tool.definitionSize()
                // Keep the best new match usable even if its schema alone exceeds the search budget.
                if (size > remaining && (addedSchema || !allowOversizedFirst)) break
                remaining -= size
                addedSchema = true
            }
            add(entry)
        }
    }

    private fun resolveName(requestedName: String, candidates: List<CatalogMcpTool>): List<CatalogMcpTool> {
        if (requestedName.isBlank()) return emptyList()
        val exact = candidates.filter {
            requestedName == it.activationName ||
                requestedName == it.runtimeTool.name ||
                requestedName == "${it.document.serverName}/${it.document.toolName}"
        }
        if (exact.isNotEmpty()) return exact
        val byToolName = candidates.filter { it.document.toolName == requestedName }
        return byToolName.takeIf { it.size == 1 }.orEmpty()
    }

    private fun Tool.definitionSize(): Int {
        val schema = parameters()?.let { Json.encodeToString(InputSchema.serializer(), it) }.orEmpty()
        return name.encodeToByteArray().size + description.encodeToByteArray().size + schema.encodeToByteArray().size
    }

    private fun loadedToolsSummary(
        tools: List<CatalogMcpTool>,
        matchesOmitted: Boolean = false,
    ): String = buildString {
        append("Available in the next model step: ")
        append(tools.joinToString(", ") { it.runtimeTool.name })
        if (matchesOmitted) {
            appendLine()
            append("Some matches were left unloaded. Narrow the search if you need another tool.")
        }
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
