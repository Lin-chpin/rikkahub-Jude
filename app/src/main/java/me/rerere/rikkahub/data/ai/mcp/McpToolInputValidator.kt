package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.math.BigDecimal

internal fun JsonObject.validateMcpToolInput(arguments: JsonObject): String? =
    if (!supportsExactValidation(this)) null else validateSchema(arguments, this, "$")

private val supportedKeywords = setOf(
    "type", "enum", "const", "required", "properties", "additionalProperties", "items",
    "minItems", "maxItems", "minLength", "maxLength", "minimum", "maximum",
    "exclusiveMinimum", "exclusiveMaximum", "multipleOf", "minProperties", "maxProperties",
    "pattern", "allOf", "anyOf", "oneOf", "not", "description", "title", "default",
)

private fun supportsExactValidation(schema: JsonObject): Boolean {
    if (containsUnresolvedReference(schema)) return false
    if (schema.keys.any { it !in supportedKeywords }) return false
    if (schema["items"] is JsonArray) return false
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

private fun validateSchema(value: JsonElement, schema: JsonObject, path: String): String? {
    val types = schema["type"]?.let { typeValue ->
        when (typeValue) {
            is JsonPrimitive -> listOfNotNull(typeValue.contentOrNull)
            is JsonArray -> typeValue.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            else -> emptyList()
        }
    }.orEmpty()
    if (types.isNotEmpty() && types.none { value.matchesType(it) }) return "$path must be ${types.joinToString(" or ")}"

    val enumValues = schema["enum"] as? JsonArray
    if (enumValues != null && value !in enumValues) return "$path must match one of the allowed values"
    schema["const"]?.let { if (value != it) return "$path must match the required value" }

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
        if (minimum != null && value.content.length < minimum) return "$path is shorter than $minimum characters"
        if (maximum != null && value.content.length > maximum) return "$path is longer than $maximum characters"
    }

    val numericValue = (value as? JsonPrimitive)?.content?.toBigDecimalOrNull()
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

private fun JsonElement.matchesType(type: String): Boolean = when (type) {
    "object" -> this is JsonObject
    "array" -> this is JsonArray
    "string" -> this is JsonPrimitive && isString
    "number" -> (this as? JsonPrimitive)?.content?.toBigDecimalOrNull() != null
    "integer" -> (this as? JsonPrimitive)?.content?.toBigDecimalOrNull()?.stripTrailingZeros()?.scale()?.let { it <= 0 } == true
    "boolean" -> (this as? JsonPrimitive)?.content == "true" || (this as? JsonPrimitive)?.content == "false"
    "null" -> (this as? JsonPrimitive)?.content == "null"
    else -> true
}
