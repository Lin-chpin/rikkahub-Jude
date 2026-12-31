package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ToolExecutionException
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import java.security.MessageDigest
import kotlin.uuid.Uuid

internal fun availableMcpTools(settings: Settings, assistant: Assistant): List<Pair<Uuid, McpTool>> =
    settings.mcpServers.filter { it.commonOptions.enable && it.id in assistant.mcpServers }
        .flatMap { server ->
            server.commonOptions.tools.filter { it.enable }.map { server.id to it }
        }

fun mcpToolName(serverId: Uuid, toolName: String): String {
    val readableName = toolName.replace(Regex("[^A-Za-z0-9_-]"), "_").take(25)
    val identity = MessageDigest.getInstance("SHA-256")
        .digest("$serverId\u0000$toolName".toByteArray(Charsets.UTF_8))
        .take(16).joinToString("") { "%02x".format(it) }
    return "mcp__${readableName}__$identity"
}

fun buildMcpTools(
    availableTools: List<Pair<Uuid, McpTool>>,
    legacyToolNames: Set<String> = emptySet(),
    execute: suspend (Uuid, String, JsonObject) -> List<UIMessagePart>,
): List<Tool> = buildList {
    val definitions = availableTools.distinctBy { (serverId, tool) -> serverId to tool.name }
    val currentTools = definitions.map { (serverId, tool) ->
        Tool(
            name = mcpToolName(serverId, tool.name),
            description = tool.description.orEmpty(),
            parameters = { tool.inputSchema },
            needsApproval = tool.needsApproval,
            execute = {
                val arguments = it.jsonObject
                val validationSchema = tool.validationSchema ?: (tool.inputSchema as? InputSchema.Obj)?.let { storedSchema ->
                    buildJsonObject {
                        put("type", "object")
                        put("properties", storedSchema.properties)
                        storedSchema.required?.let { required ->
                            put("required", JsonArray(required.map(::JsonPrimitive)))
                        }
                    }
                }
                validationSchema?.let { schemaToValidate ->
                    if (schemaToValidate.containsOneOf()) {
                        schemaToValidate.validateMcpToolInput(arguments)?.let { error ->
                            throw ToolExecutionException("argument_parsing", "mcp_one_of_validation_failed", IllegalArgumentException(error))
                        }
                    }
                }
                execute(serverId, tool.name, arguments)
            },
        )
    }
    addAll(currentTools)

    // Persisted approvals have old names. Resume only unambiguous aliases without rewriting signed history.
    legacyToolNames.filter { it.startsWith("mcp__") && currentTools.none { tool -> tool.name == it } }
        .forEach { legacyName ->
            val matches = definitions.withIndex().filter { (_, definition) ->
                "mcp__${definition.second.name}" == legacyName
            }
            when (matches.size) {
                1 -> add(currentTools[matches.single().index].copy(name = legacyName))
                in 2..Int.MAX_VALUE -> add(Tool(
                    name = legacyName,
                    description = "An ambiguous legacy MCP call; it cannot be executed safely.",
                    execute = { error("Legacy MCP tool $legacyName matches multiple servers; request the tool again.") },
                ))
            }
        }
}

internal fun JsonObject.containsOneOf(): Boolean = entries.any { (key, value) ->
    key == "oneOf" || when (value) {
        is JsonObject -> value.containsOneOf()
        is kotlinx.serialization.json.JsonArray -> value.any { (it as? JsonObject)?.containsOneOf() == true }
        else -> false
    }
}
