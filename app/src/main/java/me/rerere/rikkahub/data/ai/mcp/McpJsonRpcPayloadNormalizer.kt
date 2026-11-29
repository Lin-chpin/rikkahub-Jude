package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Moves legacy MCP tool definitions into each tool input schema before the SDK decodes ToolSchema,
 * whose typed model only retains `$defs`.
 */
internal fun normalizeMcpJsonRpcPayload(payload: String): String {
    if (!payload.contains("\"tools\"") || !payload.contains("\"definitions\"")) return payload
    val root = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return payload
    if (!payloadContainsKey(root, "tools") || !payloadContainsKey(root, "definitions")) return payload
    val (normalized, changed) = normalizePayloadElement(root)
    if (!changed) return payload
    return Json.encodeToString(JsonElement.serializer(), normalized)
}

private fun payloadContainsKey(element: JsonElement, key: String): Boolean = when (element) {
    is JsonObject -> key in element || element.values.any { payloadContainsKey(it, key) }
    is JsonArray -> element.any { payloadContainsKey(it, key) }
    else -> false
}

private fun normalizePayloadElement(
    element: JsonElement,
    inheritedDefinitions: JsonObject? = null,
): Pair<JsonElement, Boolean> = when (element) {
    is JsonObject -> {
        val tools = element["tools"] as? JsonArray
        val localDefinitions = element["definitions"] as? JsonObject
        val availableDefinitions = mergeDefinitions(inheritedDefinitions, localDefinitions)
            .takeIf { it.isNotEmpty() }
        val normalized = LinkedHashMap<String, JsonElement>()
        var changed = false

        element.forEach { (key, value) ->
            when {
                key == "definitions" && localDefinitions != null -> Unit
                key == "tools" && tools != null -> {
                    val normalizedTools = tools.map { normalizeToolSchema(it, availableDefinitions) }
                    val toolsChanged = normalizedTools != tools ||
                        (availableDefinitions != null && tools.any { it is JsonObject && "inputSchema" in it })
                    normalized[key] = JsonArray(normalizedTools)
                    changed = changed || toolsChanged
                }

                key == "definitions" -> normalized[key] = value
                else -> {
                    val (normalizedValue, valueChanged) = normalizePayloadElement(value, availableDefinitions)
                    normalized[key] = normalizedValue
                    changed = changed || valueChanged
                }
            }
        }

        if (localDefinitions != null && !changed) normalized["definitions"] = localDefinitions
        JsonObject(normalized) to changed
    }

    is JsonArray -> {
        var changed = false
        val normalized = element.map { child ->
            val (normalizedChild, childChanged) = normalizePayloadElement(child, inheritedDefinitions)
            changed = changed || childChanged
            normalizedChild
        }
        JsonArray(normalized) to changed
    }

    else -> element to false
}

private fun normalizeToolSchema(tool: JsonElement, inheritedDefinitions: JsonObject?): JsonElement {
    val toolObject = tool as? JsonObject ?: return tool
    val inputSchema = toolObject["inputSchema"] as? JsonObject ?: return tool
    val normalizedSchema = normalizeSchemaElement(inputSchema, inheritedDefinitions)
    if (normalizedSchema == inputSchema) return tool
    return JsonObject(toolObject + ("inputSchema" to normalizedSchema))
}

private fun normalizeSchemaElement(
    element: JsonElement,
    inheritedDefinitions: JsonObject? = null,
    hasInheritedDefinitions: Boolean = inheritedDefinitions?.isNotEmpty() == true,
): JsonElement = when (element) {
    is JsonObject -> {
        val legacyDefinitions = element["definitions"] as? JsonObject
        val existingDefinitions = element["\$defs"] as? JsonObject
        val mergedDefinitions = mergeDefinitions(inheritedDefinitions, legacyDefinitions, existingDefinitions)
        val hasDefinitionsContext = hasInheritedDefinitions ||
            legacyDefinitions != null || existingDefinitions != null
        val normalized = LinkedHashMap<String, JsonElement>()

        element.forEach { (key, value) ->
            when {
                key == "definitions" && legacyDefinitions != null -> Unit
                key == "\$defs" && existingDefinitions != null -> Unit
                key == "\$ref" && value is JsonPrimitive && value.isString && hasDefinitionsContext ->
                    normalized[key] = JsonPrimitive(rewriteDefinitionsReference(value.content))

                else -> normalized[key] = normalizeSchemaElement(
                    element = value,
                    hasInheritedDefinitions = hasDefinitionsContext,
                )
            }
        }

        if (mergedDefinitions.isNotEmpty()) {
            normalized["\$defs"] = normalizeSchemaElement(
                element = mergedDefinitions,
                hasInheritedDefinitions = hasDefinitionsContext,
            )
        }
        JsonObject(normalized)
    }

    is JsonArray -> JsonArray(element.map {
        normalizeSchemaElement(it, hasInheritedDefinitions = hasInheritedDefinitions)
    })
    else -> element
}

private fun mergeDefinitions(vararg sources: JsonObject?): JsonObject {
    val merged = LinkedHashMap<String, JsonElement>()
    sources.forEach { source -> source?.forEach { (name, schema) -> merged[name] = schema } }
    return JsonObject(merged)
}

private fun rewriteDefinitionsReference(reference: String): String = when {
    reference == "#/definitions" -> "#/\$defs"
    reference.startsWith("#/definitions/") -> reference.replaceFirst("#/definitions", "#/\$defs")
    else -> reference
}
