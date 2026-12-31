package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.math.BigDecimal

internal fun JsonObject.validateMcpToolInput(arguments: JsonObject): String? =
    if (!supportsExactValidation(this)) null else validateSchema(arguments, this, "$")

// Native MCP can defer unsupported schemas to the server. A command must not guess
// which oneOf branch the user is about to approve.
internal fun JsonObject.validateMcpCommandInput(arguments: JsonObject): String? {
    if (containsOneOf() && !supportsExactValidation(this)) {
        return "无法在本地严格校验 oneOf，请查看 --help 或使用完整加载。"
    }
    return validateMcpToolInput(arguments)
}

// Unsupported annotations on one field must not disable type checks on its siblings.
// Only unconditional constraints are safe to retain in a partial projection.
internal fun JsonObject.validateProxyInput(arguments: JsonObject): String? {
    if (supportsExactValidation(this)) return validateSchema(arguments, this, "$")
    if (containsOneOf()) return "无法严格校验 oneOf，请用 mcp_inspect 查看说明或使用完整加载。"
    return validateSchema(arguments, basicConstraints(), "$")
}

private fun JsonObject.basicConstraints(): JsonObject = buildJsonObject {
    for ((key, value) in this@basicConstraints) {
        when (key) {
            "type", "required", "enum", "const" -> put(key, value)
            "properties" -> if (value is JsonObject) put(key, JsonObject(value.mapValues { (_, child) ->
                (child as? JsonObject)?.basicConstraints() ?: child
            }))
            "items" -> if (value is JsonObject) put(key, value.basicConstraints())
            "additionalProperties" -> if ("patternProperties" !in this@basicConstraints) {
                put(key, (value as? JsonObject)?.basicConstraints() ?: value)
            }
            "allOf" -> if (value is JsonArray) put(key, JsonArray(value.mapNotNull {
                (it as? JsonObject)?.basicConstraints()
            }))
        }
    }
}

private val supportedKeywords = setOf(
    "\$defs", "definitions", "\$schema", "examples", "deprecated", "readOnly", "writeOnly",
    "type", "enum", "const", "required", "properties", "additionalProperties", "items",
    "minItems", "maxItems", "minLength", "maxLength", "minimum", "maximum",
    "exclusiveMinimum", "exclusiveMaximum", "multipleOf", "minProperties", "maxProperties",
    "pattern", "allOf", "anyOf", "oneOf", "not", "description", "title", "default",
)

private fun supportsExactValidation(schema: JsonObject): Boolean {
    if (containsUnresolvedReference(schema)) return false
    if (schema.keys.any { it !in supportedKeywords }) return false
    if (schema["items"]?.let { it !is JsonObject } == true) return false
    if (schema["multipleOf"]?.let { (it as? JsonPrimitive)?.content?.toBigDecimalOrNull()?.signum() != 1 } == true) return false
    if (listOf("exclusiveMinimum", "exclusiveMaximum").any { key ->
            schema[key]?.let { it !is JsonPrimitive || it.doubleOrNull == null } == true
        }
    ) return false
    if ("pattern" in schema) return false
    val schemaValues = buildList {
        (schema["properties"] as? JsonObject)?.values?.let(::addAll)
        schema["additionalProperties"]?.takeIf { it is JsonObject }?.let(::add)
        schema["items"]?.takeIf { it is JsonObject }?.let(::add)
        listOf("allOf", "anyOf", "oneOf").forEach { key ->
            (schema[key] as? JsonArray)?.let(::addAll)
        }
        schema["not"]?.let(::add)
    }
    return schemaValues.all { (it as? JsonObject)?.let(::supportsExactValidation) == true }
}

private fun containsUnresolvedReference(element: JsonElement): Boolean = when (element) {
    is JsonObject -> {
        val description = (element["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        description.contains("[Schema ref:") || description.contains("[Recursive schema truncated;") ||
            element.values.any(::containsUnresolvedReference)
    }
    is JsonArray -> element.any(::containsUnresolvedReference)
    else -> false
}

// JSON Schema treats 1, 1.0 and 1e0 as equal, including nested enum values.
private fun JsonElement.sameSchemaValue(other: JsonElement): Boolean {
    if (this == other) return true
    return when {
        this is JsonPrimitive && other is JsonPrimitive && !isString && !other.isString -> {
            val a = content.toBigDecimalOrNull() ?: return false
            val b = other.content.toBigDecimalOrNull() ?: return false
            a.compareTo(b) == 0
        }
        this is JsonArray && other is JsonArray -> size == other.size &&
            indices.all { this[it].sameSchemaValue(other[it]) }
        this is JsonObject && other is JsonObject -> keys == other.keys &&
            all { (key, child) -> child.sameSchemaValue(other.getValue(key)) }
        else -> false
    }
}

private fun validateSchema(value: JsonElement, schema: JsonObject, path: String): String? {
    val types = schema["type"]?.let { typeValue ->
        when (typeValue) {
            is JsonPrimitive -> listOfNotNull(typeValue.contentOrNull)
            is JsonArray -> typeValue.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            else -> emptyList()
        }
    }.orEmpty()
    if (types.isNotEmpty() && types.none { value.matchesMcpType(it) }) return "$path must be ${types.joinToString(" or ")}"

    val enumValues = schema["enum"] as? JsonArray
    if (enumValues != null && enumValues.none { value.sameSchemaValue(it) }) return "$path must match one of the allowed values"
    schema["const"]?.let { if (!value.sameSchemaValue(it)) return "$path must match the required value" }

    val required = (schema["required"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    val objectValue = value as? JsonObject
    if (objectValue != null) {
        val minimum = (schema["minProperties"] as? JsonPrimitive)?.content?.toIntOrNull()
        val maximum = (schema["maxProperties"] as? JsonPrimitive)?.content?.toIntOrNull()
        if (minimum != null && objectValue.size < minimum) return "$path must contain at least $minimum properties"
        if (maximum != null && objectValue.size > maximum) return "$path must contain at most $maximum properties"
        val missing = required.firstOrNull { it !in objectValue }
        if (missing != null) return "$path.$missing is required"

        val properties = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
        objectValue.forEach { (name, child) ->
            val childSchema = properties[name] as? JsonObject
            if (childSchema == null) {
                if ((schema["additionalProperties"] as? JsonPrimitive)?.content == "false") {
                    return "$path.$name is not allowed"
                }
                (schema["additionalProperties"] as? JsonObject)?.let { additionalSchema ->
                    validateSchema(child, additionalSchema, "$path.$name")?.let { return it }
                }
            } else {
                validateSchema(child, childSchema, "$path.$name")?.let { return it }
            }
        }
    }

    val arrayValue = value as? JsonArray
    if (arrayValue != null) {
        val itemSchema = schema["items"] as? JsonObject
        if (itemSchema != null) {
            arrayValue.forEachIndexed { index, child ->
                validateSchema(child, itemSchema, "$path[$index]")?.let { return it }
            }
        }
        val minimum = (schema["minItems"] as? JsonPrimitive)?.content?.toIntOrNull()
        val maximum = (schema["maxItems"] as? JsonPrimitive)?.content?.toIntOrNull()
        if (minimum != null && arrayValue.size < minimum) return "$path must contain at least $minimum items"
        if (maximum != null && arrayValue.size > maximum) return "$path must contain at most $maximum items"
    }

    if (value is JsonPrimitive && value.isString) {
        val minimum = (schema["minLength"] as? JsonPrimitive)?.content?.toIntOrNull()
        val maximum = (schema["maxLength"] as? JsonPrimitive)?.content?.toIntOrNull()
        val length = value.content.codePointCount(0, value.content.length)
        if (minimum != null && length < minimum) return "$path is shorter than $minimum characters"
        if (maximum != null && length > maximum) return "$path is longer than $maximum characters"
    }

    val numericValue = (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toBigDecimalOrNull()
    if (numericValue != null) {
        val minimum = (schema["minimum"] as? JsonPrimitive)?.content?.toBigDecimalOrNull()
        val maximum = (schema["maximum"] as? JsonPrimitive)?.content?.toBigDecimalOrNull()
        val exclusiveMinimum = (schema["exclusiveMinimum"] as? JsonPrimitive)?.content?.toBigDecimalOrNull()
        val exclusiveMaximum = (schema["exclusiveMaximum"] as? JsonPrimitive)?.content?.toBigDecimalOrNull()
        val multipleOf = (schema["multipleOf"] as? JsonPrimitive)?.content?.toBigDecimalOrNull()
        if (minimum != null && numericValue < minimum) return "$path must be at least $minimum"
        if (maximum != null && numericValue > maximum) return "$path must be at most $maximum"
        if (exclusiveMinimum != null && numericValue <= exclusiveMinimum) return "$path must be greater than $exclusiveMinimum"
        if (exclusiveMaximum != null && numericValue >= exclusiveMaximum) return "$path must be less than $exclusiveMaximum"
        if (multipleOf != null && numericValue.remainder(multipleOf).compareTo(BigDecimal.ZERO) != 0) {
            return "$path must be a multiple of $multipleOf"
        }
    }

    val allOf = schema["allOf"] as? JsonArray
    allOf?.forEach { branch ->
        val branchSchema = branch as? JsonObject ?: return@forEach
        validateSchema(value, branchSchema, path)?.let { return it }
    }

    val anyOf = schema["anyOf"] as? JsonArray
    if (anyOf != null && anyOf.none { (it as? JsonObject)?.let { branch -> validateSchema(value, branch, path) == null } == true }) {
        return "$path does not match any allowed schema"
    }

    val oneOf = schema["oneOf"] as? JsonArray
    if (oneOf != null) {
        val matchingBranches = oneOf.count { (it as? JsonObject)?.let { branch -> validateSchema(value, branch, path) == null } == true }
        if (matchingBranches != 1) return "$path must match exactly one schema branch, but matched $matchingBranches"
    }

    (schema["not"] as? JsonObject)?.let { forbiddenSchema ->
        if (validateSchema(value, forbiddenSchema, path) == null) return "$path matches a forbidden schema"
    }

    return null
}

internal fun JsonElement.matchesMcpType(type: String): Boolean = when (type) {
    "object" -> this is JsonObject
    "array" -> this is JsonArray
    "string" -> this is JsonPrimitive && isString
    "number" -> this is JsonPrimitive && !isString && content.toBigDecimalOrNull() != null
    "integer" -> this is JsonPrimitive && !isString && content.toBigDecimalOrNull()?.stripTrailingZeros()?.scale()?.let { it <= 0 } == true
    "boolean" -> this is JsonPrimitive && !isString && (content == "true" || content == "false")
    "null" -> this is kotlinx.serialization.json.JsonNull
    else -> true
}
