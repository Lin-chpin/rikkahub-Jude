package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl

private const val GEMINI_API_HOST = "generativelanguage.googleapis.com"
private val geminiSchemaFormats = setOf("enum", "date-time")

private val geminiSchemaFields = setOf(
    "type",
    "format",
    "description",
    "nullable",
    "enum",
    "items",
    "maxItems",
    "minItems",
    "properties",
    "required",
    "minimum",
    "maximum",
    "minLength",
    "maxLength",
    "anyOf",
)

/** True only for the Google Gemini API host, not lookalike or other OpenAI-compatible hosts. */
internal fun isGeminiOpenAiEndpoint(baseUrl: String): Boolean =
    runCatching { baseUrl.toHttpUrl().host.equals(GEMINI_API_HOST, ignoreCase = true) }.getOrDefault(false)

/**
 * Reduce JSON Schema tool definitions to Gemini's supported Schema subset. MCP ingestion expands
 * local references while their definitions are available; a residual `$ref` is dropped by the
 * allowlist here because this provider layer has no reference document to resolve it against.
 */
internal fun JsonElement.toGeminiToolSchema(): JsonElement = normalizeGeminiSchema(this)

private fun normalizeGeminiSchema(schema: JsonElement): JsonElement = when (schema) {
    is JsonObject -> normalizeGeminiSchemaObject(schema)
    is JsonArray -> JsonArray(schema.map(::normalizeGeminiSchema))
    else -> schema
}

private fun normalizeGeminiSchemaObject(
    schema: JsonObject,
    deferRequiredFiltering: Boolean = false,
): JsonObject {
    if (isNullSchema(schema) && schema.keys.all { it == "type" || it == "description" }) {
        val withoutType = JsonObject(schema - "type")
        return JsonObject(withoutType + ("nullable" to JsonPrimitive(true)))
    }

    val baseFields = setOf("type", "required", "anyOf", "oneOf", "allOf", "const", "enum")
    var normalized = buildJsonObject {
        schema.forEach { (key, value) ->
            if (key !in geminiSchemaFields || key in baseFields) return@forEach
            when (key) {
                "properties" -> {
                    val properties = value as? JsonObject
                    if (properties != null) {
                        put("properties", JsonObject(properties.mapValues { (_, child) -> normalizeGeminiSchema(child) }))
                    }
                }

                "items" -> put(
                    key,
                    if (value is JsonArray) normalizeTupleItems(value) else normalizeGeminiSchema(value),
                )
                "format" -> {
                    val format = value as? JsonPrimitive
                    if (format?.isString == true && format.content in geminiSchemaFormats) put(key, value)
                }
                else -> put(key, value)
            }
        }
        (schema["type"] as? JsonPrimitive)
            ?.takeIf { it.isString && !it.content.equals("null", ignoreCase = true) }
            ?.let { put("type", it) }
        (schema["required"] as? JsonArray)?.let { put("required", it) }
    }

    val declaredType = schema["type"]
    val allowsString = declaredType == null ||
        (declaredType as? JsonPrimitive)?.let { it.isString && it.content == "string" } == true ||
        (declaredType as? JsonArray)?.any {
            (it as? JsonPrimitive)?.let { type -> type.isString && type.content == "string" } == true
        } == true
    val hasExplicitType = declaredType != null

    (schema["enum"] as? JsonArray)?.let { values ->
        if (allowsString && values.all { (it as? JsonPrimitive)?.isString == true }) {
            if (!hasExplicitType) normalized = JsonObject(normalized + ("type" to JsonPrimitive("string")))
            if (values.isNotEmpty()) {
                normalized = JsonObject(normalized + ("enum" to JsonArray(values.distinct())))
            } else {
                normalized = appendSchemaDescription(
                    normalized,
                    "[Empty enum constraint omitted because Gemini requires at least one enum value.]",
                )
            }
        } else {
            normalized = appendSchemaDescription(
                normalized,
                "[Non-string enum constraint omitted because Gemini Schema enum values must be strings.]",
            )
        }
    }

    schema["const"]?.let { constValue ->
        val stringConstant = (constValue as? JsonPrimitive)?.isString == true
        if (!allowsString || !stringConstant) {
            normalized = appendSchemaDescription(
                normalized,
                "[Non-string const constraint omitted because Gemini Schema enum values must be strings.]",
            )
        } else {
            if (!hasExplicitType) normalized = JsonObject(normalized + ("type" to JsonPrimitive("string")))
            val existingEnum = normalized["enum"] as? JsonArray
            val allowedValues = existingEnum?.filter { it == constValue } ?: listOf(constValue)
            if (allowedValues.isNotEmpty()) {
                normalized = JsonObject(normalized + ("enum" to JsonArray(allowedValues.distinct())))
            } else {
                normalized = JsonObject(normalized - "enum")
                normalized = appendSchemaDescription(
                    normalized,
                    "[Conflicting enum and const constraints omitted.]",
                )
            }
        }
    }

    val unsupportedFormat = (schema["format"] as? JsonPrimitive)
        ?.takeIf { it.isString && it.content !in geminiSchemaFormats }
        ?.content
    if (unsupportedFormat != null) {
        normalized = appendSchemaDescription(normalized, "[String format hint: $unsupportedFormat]")
    }

    val allOf = schema["allOf"] as? JsonArray
    val allOfConflicts = linkedSetOf<String>()
    allOf?.forEach { branch ->
        val branchSchema = branch as? JsonObject ?: return@forEach
        val normalizedBranch = normalizeGeminiSchemaObject(branchSchema, deferRequiredFiltering = true)
        // Gemini does not accept allOf. Merge supported intersections and keep a description when
        // incompatible legacy constraints must be omitted from the provider request.
        normalized = mergeGeminiConjunction(normalized, normalizedBranch, allOfConflicts)
    }
    if (allOfConflicts.isNotEmpty()) {
        normalized = appendSchemaDescription(
            normalized,
            "[Unmerged allOf constraints: ${allOfConflicts.sorted().joinToString(", ")}]",
        )
    }

    val schemaUnions = buildList {
        (schema["anyOf"] as? JsonArray)?.let { add("anyOf" to it) }
        (schema["oneOf"] as? JsonArray)?.let { add("oneOf" to it) }
    }
    if (
        (schema["properties"] as? JsonObject) != null &&
        schema["type"] !is JsonArray &&
        schemaUnions.size == 1 &&
        schemaUnions.single().second.isNotEmpty() &&
        schemaUnions.single().second.all(::isRequiredOnlyBranch)
    ) {
        val properties = (schema["properties"] as JsonObject).keys
        val choices = schemaUnions.single().second.mapNotNull { branch ->
            ((branch as JsonObject)["required"] as JsonArray)
                .mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
                .filter { it in properties }
                .distinct()
                .takeIf { it.isNotEmpty() }
                ?.joinToString(" + ")
        }.distinct()
        if (choices.size == schemaUnions.single().second.size) {
            val relation = if (schemaUnions.single().first == "oneOf") {
                "exactly one option"
            } else {
                "one or more options"
            }
            val note = "[Choose $relation by including these required field combinations: ${choices.joinToString("; ")}.]"
            return if (deferRequiredFiltering) {
                appendSchemaDescription(normalized, note)
            } else {
                filterRequiredProperties(appendSchemaDescription(normalized, note))
            }
        }
    }

    val unionGroups = buildList<List<JsonElement>> {
        (schema["type"] as? JsonArray)?.let { typeArray ->
            add(typeArray.mapNotNull { type ->
                (type as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.content
                    ?.let(::typeSchema)
            })
        }
        (schema["anyOf"] as? JsonArray)?.let(::add)
        (schema["oneOf"] as? JsonArray)?.let {
            // Gemini supports anyOf but not oneOf. This conversion can admit overlapping branches.
            add(it)
        }
    }.filter { it.isNotEmpty() }

    if (unionGroups.isEmpty()) {
        return if (deferRequiredFiltering) normalized else filterRequiredProperties(normalized)
    }

    val nullAllowed = unionGroups.all { group -> group.any(::isNullSchema) }
    val normalizedGroups = unionGroups.map { group ->
        group.filterNot(::isNullSchema).mapNotNull { branch ->
            when (branch) {
                is JsonObject -> normalizeGeminiSchemaObject(branch, deferRequiredFiltering = true)
                is JsonArray -> normalizeGeminiSchema(branch) as? JsonObject
                else -> null
            }
        }.distinct()
    }
    var alternatives = listOf(normalized)
    normalizedGroups.forEach { group ->
        alternatives = if (group.isEmpty()) {
            emptyList()
        } else {
            alternatives.flatMap { current ->
                group.map { branch -> mergeGeminiConjunction(current, branch) }
            }.distinct()
        }
    }

    val unionResult = when {
        alternatives.isEmpty() && nullAllowed -> JsonObject(normalized + ("nullable" to JsonPrimitive(true)))
        alternatives.isEmpty() -> appendSchemaDescription(
            normalized,
            "[No supported non-null schema alternatives remain after Gemini normalization.]",
        )
        alternatives.size == 1 && nullAllowed -> JsonObject(alternatives.single() + ("nullable" to JsonPrimitive(true)))
        alternatives.size == 1 -> alternatives.single()
        else -> buildJsonObject {
            put("anyOf", JsonArray(alternatives))
            if (nullAllowed) put("nullable", JsonPrimitive(true))
        }
    }

    val withExclusivityReminder = if (schema["oneOf"] is JsonArray && alternatives.size > 1) {
        val description = unionResult["description"]
        val reminder = JsonPrimitive("[Provide arguments matching exactly one option]")
        JsonObject(unionResult + ("description" to if (description == null) {
            reminder
        } else {
            combineDescriptions(description, reminder)
        }))
    } else {
        unionResult
    }

    return if (deferRequiredFiltering) withExclusivityReminder else filterRequiredProperties(withExclusivityReminder)
}

private fun typeSchema(type: String): JsonObject =
    buildJsonObject { put("type", JsonPrimitive(type)) }

private fun normalizeTupleItems(items: JsonArray): JsonObject {
    val alternatives = items.map(::normalizeGeminiSchema).filterIsInstance<JsonObject>().distinct()
    val tupleDescription = "[Tuple item schemas are represented as a single item schema without position-specific constraints.]"
    val itemSchema = when (alternatives.size) {
        0 -> JsonObject(emptyMap())
        1 -> alternatives.single()
        else -> buildJsonObject { put("anyOf", JsonArray(alternatives)) }
    }
    return appendSchemaDescription(itemSchema, tupleDescription)
}

private fun isRequiredOnlyBranch(branch: JsonElement): Boolean {
    val schema = branch as? JsonObject ?: return false
    val required = schema["required"] as? JsonArray ?: return false
    return schema.keys == setOf("required") && required.isNotEmpty() &&
        required.all { (it as? JsonPrimitive)?.isString == true }
}

private fun filterRequiredProperties(schema: JsonObject): JsonObject {
    val normalizedChildren = schema.toMutableMap()
    (schema["properties"] as? JsonObject)?.let { properties ->
        normalizedChildren["properties"] = JsonObject(properties.mapValues { (_, child) ->
            if (child is JsonObject) filterRequiredProperties(child) else child
        })
    }
    (schema["items"] as? JsonObject)?.let { items ->
        normalizedChildren["items"] = filterRequiredProperties(items)
    }
    (schema["anyOf"] as? JsonArray)?.let { branches ->
        normalizedChildren["anyOf"] = JsonArray(branches.map { branch ->
            if (branch is JsonObject) filterRequiredProperties(branch) else branch
        })
    }

    val required = schema["required"] as? JsonArray ?: return JsonObject(normalizedChildren)
    val availableNames = (schema["properties"] as? JsonObject)?.keys.orEmpty()
    val filteredRequired = JsonArray(required.filter { item ->
        (item as? JsonPrimitive)?.takeIf { it.isString }?.content in availableNames
    })
    if (filteredRequired.isEmpty()) normalizedChildren.remove("required")
    else normalizedChildren["required"] = filteredRequired
    return JsonObject(normalizedChildren)
}

private fun mergeGeminiConjunction(
    left: JsonObject,
    right: JsonObject,
    conflicts: MutableSet<String>? = null,
): JsonObject {
    val merged = left.toMutableMap()
    right.forEach { (key, rightValue) ->
        val leftValue = merged[key]
        if (leftValue == null || leftValue == rightValue) {
            merged[key] = rightValue
            return@forEach
        }

        merged[key] = when (key) {
            "type" -> mergeGeminiTypes(leftValue, rightValue) ?: leftValue.also { conflicts?.add(key) }
            "properties" -> mergeGeminiProperties(leftValue, rightValue, conflicts)
            "required" -> mergeRequiredNames(leftValue, rightValue)
            "enum" -> intersectEnums(leftValue, rightValue).also { result ->
                if ((result as? JsonArray)?.isEmpty() == true) conflicts?.add(key)
            }
            "items" -> {
                val leftItems = leftValue as? JsonObject
                val rightItems = rightValue as? JsonObject
                if (leftItems != null && rightItems != null) {
                    mergeGeminiConjunction(leftItems, rightItems, conflicts)
                } else {
                    conflicts?.add(key)
                    leftValue
                }
            }

            "anyOf" -> intersectAnyOf(leftValue, rightValue).also { result ->
                if ((result as? JsonArray)?.isEmpty() == true) conflicts?.add(key)
            }
            "minimum", "minLength", "minItems" ->
                stricterBound(leftValue, rightValue, chooseLarger = true)
                    ?: leftValue.also { conflicts?.add(key) }

            "maximum", "maxLength", "maxItems" ->
                stricterBound(leftValue, rightValue, chooseLarger = false)
                    ?: leftValue.also { conflicts?.add(key) }

            "nullable" -> intersectNullable(leftValue, rightValue)
            "description" -> combineDescriptions(leftValue, rightValue)
            else -> leftValue.also { conflicts?.add(key) }
        }
    }
    return JsonObject(merged)
}

private fun mergeGeminiProperties(
    left: JsonElement,
    right: JsonElement,
    conflicts: MutableSet<String>? = null,
): JsonElement {
    val leftProperties = left as? JsonObject ?: return left.also { conflicts?.add("properties") }
    val rightProperties = right as? JsonObject ?: return left.also { conflicts?.add("properties") }
    val merged = leftProperties.toMutableMap()
    rightProperties.forEach { (name, rightSchema) ->
        val leftSchema = merged[name]
        merged[name] = if (leftSchema is JsonObject && rightSchema is JsonObject) {
            mergeGeminiConjunction(leftSchema, rightSchema, conflicts)
        } else {
            if (leftSchema != rightSchema) conflicts?.add("properties.$name")
            rightSchema
        }
    }
    return JsonObject(merged)
}

private fun mergeGeminiTypes(left: JsonElement, right: JsonElement): JsonElement? {
    fun values(value: JsonElement): Set<String>? = when (value) {
        is JsonPrimitive -> value.takeIf { it.isString }?.content?.let(::setOf)
        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.takeIf { type -> type.isString }?.content }
            .takeIf { it.size == value.size }
            ?.toSet()
        else -> null
    }

    val leftTypes = values(left) ?: return null
    val rightTypes = values(right) ?: return null
    val intersection = (leftTypes intersect rightTypes).toMutableSet()
    if (("number" in leftTypes && "integer" in rightTypes) ||
        ("integer" in leftTypes && "number" in rightTypes)
    ) {
        intersection += "integer"
    }
    return when (intersection.size) {
        0 -> null
        1 -> JsonPrimitive(intersection.single())
        else -> JsonArray(intersection.map { JsonPrimitive(it) })
    }
}

private fun mergeRequiredNames(left: JsonElement, right: JsonElement): JsonElement {
    val leftNames = left as? JsonArray ?: return right
    val rightNames = right as? JsonArray ?: return left
    return JsonArray((leftNames + rightNames).distinct())
}

private fun intersectEnums(left: JsonElement, right: JsonElement): JsonElement {
    val leftValues = left as? JsonArray ?: return right
    val rightValues = right as? JsonArray ?: return left
    return JsonArray(leftValues.filter { it in rightValues })
}

private fun intersectAnyOf(left: JsonElement, right: JsonElement): JsonElement {
    val leftBranches = left as? JsonArray ?: return left
    val rightBranches = right as? JsonArray ?: return left
    return JsonArray(leftBranches.flatMap { leftBranch ->
        rightBranches.mapNotNull { rightBranch ->
            if (leftBranch is JsonObject && rightBranch is JsonObject) {
                mergeGeminiConjunction(leftBranch, rightBranch)
            } else if (leftBranch == rightBranch) {
                leftBranch
            } else {
                null
            }
        }
    })
}

private fun stricterBound(left: JsonElement, right: JsonElement, chooseLarger: Boolean): JsonElement? {
    val leftNumber = (left as? JsonPrimitive)?.content?.toBigDecimalOrNull() ?: return null
    val rightNumber = (right as? JsonPrimitive)?.content?.toBigDecimalOrNull() ?: return null
    val comparison = leftNumber.compareTo(rightNumber)
    return if ((chooseLarger && comparison >= 0) || (!chooseLarger && comparison <= 0)) left else right
}

private fun intersectNullable(left: JsonElement, right: JsonElement): JsonElement {
    val leftValue = (left as? JsonPrimitive)?.booleanOrNull ?: return right
    val rightValue = (right as? JsonPrimitive)?.booleanOrNull ?: return left
    return JsonPrimitive(leftValue && rightValue)
}

private fun combineDescriptions(left: JsonElement, right: JsonElement): JsonElement {
    val leftText = (left as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return left
    val rightText = (right as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return left
    return JsonPrimitive(listOf(leftText, rightText).distinct().joinToString("\n"))
}

private fun appendSchemaDescription(schema: JsonObject, note: String): JsonObject {
    val current = (schema["description"] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
    return JsonObject(schema + ("description" to JsonPrimitive(
        listOfNotNull(current?.takeIf { it.isNotBlank() }, note).distinct().joinToString("\n\n"),
    )))
}

private fun isNullSchema(schema: JsonElement): Boolean {
    val type = (schema as? JsonObject)?.get("type") ?: return false
    return when (type) {
        is JsonPrimitive -> type.isString && type.content.equals("null", ignoreCase = true)
        is JsonArray -> {
            val types = type.filterIsInstance<JsonPrimitive>().filter { it.isString }
            types.isNotEmpty() && types.all { it.content.equals("null", ignoreCase = true) }
        }

        else -> false
    }
}
