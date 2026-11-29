package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Resolves local JSON Pointer references while source definitions are available. Recursive paths
 * expand twice before being cut with an explanatory description, so persisted schemas stay finite.
 */
internal fun JsonObject.expandInternalSchemaReferences(mergeAllOf: Boolean = true): JsonObject {
    val expanded = expandSchemaElement(this, this, emptyMap())
    return (if (mergeAllOf) normalizeAllOfElement(expanded) else expanded) as? JsonObject ?: this
}

private fun expandSchemaElement(
    element: JsonElement,
    documentRoot: JsonObject,
    activeReferences: Map<String, Int>,
): JsonElement = when (element) {
    is JsonObject -> {
        val referenceElement = element["\$ref"] as? JsonPrimitive
        val reference = referenceElement?.takeIf { it.isString }?.content
        val target = reference?.let { resolveLocalReference(documentRoot, it) }
        val expansionCount = reference?.let { activeReferences[it] } ?: 0
        if (reference != null && target != null && expansionCount < 2) {
            val expandedTarget = expandSchemaElement(
                element = target,
                documentRoot = documentRoot,
                activeReferences = activeReferences + (reference to (expansionCount + 1)),
            )
            val siblings = JsonObject(element.filterKeys { it != "\$ref" }.mapValues { (_, value) ->
                expandSchemaElement(value, documentRoot, activeReferences)
            })
            if (expandedTarget is JsonObject) {
                mergeReferencedSchema(expandedTarget, siblings)
            } else {
                expandedTarget
            }
        } else {
            val siblings = JsonObject(element.filterKeys { it != "\$ref" }.mapValues { (_, value) ->
                expandSchemaElement(value, documentRoot, activeReferences)
            })
            when {
                reference == null -> siblings
                target == null -> siblings.withReferenceDescription(
                    note = "[Schema ref: $reference was not expanded; remaining sibling constraints were retained]",
                )
                else -> siblings.withReferenceDescription(
                    note = "[Recursive schema truncated; repeats structure of ${schemaReferenceName(reference)}]",
                    fallbackType = (target as? JsonObject)?.get("type"),
                )
            }
        }
    }

    is JsonArray -> JsonArray(element.map { expandSchemaElement(it, documentRoot, activeReferences) })
    else -> element
}

private fun JsonObject.withReferenceDescription(
    note: String,
    fallbackType: JsonElement? = null,
): JsonObject = buildJsonObject {
    this@withReferenceDescription.forEach { (key, value) ->
        if (key != "description") put(key, value)
    }
    if ("type" !in this@withReferenceDescription) {
        put("type", fallbackType ?: JsonPrimitive("object"))
    }
    val currentDescription = (this@withReferenceDescription["description"] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
    put("description", listOfNotNull(currentDescription?.takeIf { it.isNotBlank() }, note).joinToString("\n\n"))
}

private fun schemaReferenceName(reference: String): String =
    reference.substringAfterLast('/').takeIf { it.isNotBlank() } ?: reference

private fun mergeReferencedSchema(target: JsonObject, siblings: JsonObject): JsonObject {
    val merged = target.toMutableMap()
    val additionalConstraints = mutableListOf<JsonObject>()
    siblings.forEach { (key, siblingValue) ->
        val targetValue = merged[key]
        if (targetValue == null || targetValue == siblingValue) {
            merged[key] = siblingValue
            return@forEach
        }

        when (key) {
            "properties" -> merged[key] = mergePropertySchemas(targetValue, siblingValue)
            "required" -> merged[key] = mergeRequiredNames(targetValue, siblingValue)
            "items" -> {
                if (targetValue is JsonObject && siblingValue is JsonObject) {
                    merged[key] = mergeReferencedSchema(targetValue, siblingValue)
                } else {
                    additionalConstraints += buildJsonObject { put(key, siblingValue) }
                }
            }

            "allOf" -> {
                val targetSchemas = targetValue as? JsonArray
                val siblingSchemas = siblingValue as? JsonArray
                if (targetSchemas != null && siblingSchemas != null) {
                    merged[key] = JsonArray((targetSchemas + siblingSchemas).distinct())
                } else {
                    additionalConstraints += buildJsonObject { put(key, siblingValue) }
                }
            }

            "enum" -> {
                val targetValues = targetValue as? JsonArray
                val siblingValues = siblingValue as? JsonArray
                val intersection = if (targetValues != null && siblingValues != null) {
                    targetValues.filter { it in siblingValues }
                } else {
                    emptyList()
                }
                if (intersection.isNotEmpty()) {
                    merged[key] = JsonArray(intersection)
                } else {
                    additionalConstraints += buildJsonObject { put(key, siblingValue) }
                }
            }

            "minimum", "exclusiveMinimum", "minLength", "minItems", "minProperties" -> {
                merged[key] = mergeNumericBound(targetValue, siblingValue, chooseLarger = true)
                    ?: run { additionalConstraints += buildJsonObject { put(key, siblingValue) }; targetValue }
            }

            "maximum", "exclusiveMaximum", "maxLength", "maxItems", "maxProperties" -> {
                merged[key] = mergeNumericBound(targetValue, siblingValue, chooseLarger = false)
                    ?: run { additionalConstraints += buildJsonObject { put(key, siblingValue) }; targetValue }
            }

            "description", "title", "default", "examples", "example" -> merged[key] = siblingValue
            else -> additionalConstraints += buildJsonObject { put(key, siblingValue) }
        }
    }

    if (additionalConstraints.isNotEmpty()) {
        val allOf = merged["allOf"] as? JsonArray ?: JsonArray(emptyList())
        merged["allOf"] = JsonArray((allOf + additionalConstraints).distinct())
    }
    return JsonObject(merged)
}

private fun normalizeAllOfElement(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> {
        val normalizedChildren = JsonObject(element.mapValues { (_, value) -> normalizeAllOfElement(value) })
        val allOf = normalizedChildren["allOf"] as? JsonArray ?: return normalizedChildren
        var merged = JsonObject(normalizedChildren.filterKeys { it != "allOf" })
        val skippedBranches = mutableListOf<String>()

        allOf.forEach { branch ->
            val branchSchema = branch as? JsonObject
            val combined = branchSchema?.let { mergeAllOfBranches(merged, it) }
            if (combined == null) {
                skippedBranches += summarizeAllOfBranch(branch)
            } else {
                merged = combined
            }
        }

        if (skippedBranches.isEmpty()) {
            merged
        } else {
            val note = skippedBranches.distinct().joinToString("\n") { "[Unmerged allOf branch: $it]" }
            val currentDescription = (merged["description"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
            JsonObject(merged + ("description" to JsonPrimitive(
                listOfNotNull(currentDescription?.takeIf { it.isNotBlank() }, note).joinToString("\n\n"),
            )))
        }
    }

    is JsonArray -> JsonArray(element.map(::normalizeAllOfElement))
    else -> element
}

private fun mergeAllOfBranches(left: JsonObject, right: JsonObject): JsonObject? {
    val merged = left.toMutableMap()
    right.forEach { (key, rightValue) ->
        val leftValue = merged[key]
        if (leftValue == null || leftValue == rightValue) {
            merged[key] = rightValue
            return@forEach
        }

        val combined = when (key) {
            "type" -> intersectSchemaTypes(leftValue, rightValue) ?: return null
            "properties" -> mergeAllOfProperties(leftValue, rightValue) ?: return null
            "required" -> mergeRequiredNames(leftValue, rightValue)
            "description" -> combineSchemaDescriptions(leftValue, rightValue) ?: return null
            "minimum", "exclusiveMinimum", "minLength", "minItems", "minProperties" ->
                mergeNumericBound(leftValue, rightValue, chooseLarger = true) ?: return null

            "maximum", "exclusiveMaximum", "maxLength", "maxItems", "maxProperties" ->
                mergeNumericBound(leftValue, rightValue, chooseLarger = false) ?: return null

            "enum" -> intersectSchemaEnums(leftValue, rightValue) ?: return null
            "items" -> {
                val leftItems = leftValue as? JsonObject ?: return null
                val rightItems = rightValue as? JsonObject ?: return null
                mergeAllOfBranches(leftItems, rightItems) ?: return null
            }

            "nullable" -> {
                val leftNullable = (leftValue as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: return null
                val rightNullable = (rightValue as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: return null
                JsonPrimitive(leftNullable && rightNullable)
            }

            else -> return null
        }
        merged[key] = combined
    }
    return JsonObject(merged)
}

private fun intersectSchemaTypes(left: JsonElement, right: JsonElement): JsonElement? {
    fun typeNames(value: JsonElement): Set<String>? = when (value) {
        is JsonPrimitive -> value.takeIf { it.isString }?.content?.let(::setOf)
        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
            .takeIf { it.size == value.size }
            ?.toSet()

        else -> null
    }

    val leftNames = typeNames(left) ?: return null
    val rightNames = typeNames(right) ?: return null
    val intersection = (leftNames intersect rightNames).toMutableSet()
    if (("number" in leftNames && "integer" in rightNames) ||
        ("integer" in leftNames && "number" in rightNames)
    ) {
        intersection += "integer"
    }
    return when (intersection.size) {
        0 -> null
        1 -> JsonPrimitive(intersection.single())
        else -> JsonArray(intersection.map(::JsonPrimitive))
    }
}

private fun mergeAllOfProperties(left: JsonElement, right: JsonElement): JsonObject? {
    val leftProperties = left as? JsonObject ?: return null
    val rightProperties = right as? JsonObject ?: return null
    val merged = leftProperties.toMutableMap()
    rightProperties.forEach { (name, rightSchema) ->
        val leftSchema = merged[name]
        merged[name] = when {
            leftSchema == null || leftSchema == rightSchema -> rightSchema
            leftSchema is JsonObject && rightSchema is JsonObject ->
                mergeAllOfBranches(leftSchema, rightSchema) ?: return null

            else -> return null
        }
    }
    return JsonObject(merged)
}

private fun intersectSchemaEnums(left: JsonElement, right: JsonElement): JsonArray? {
    val leftValues = left as? JsonArray ?: return null
    val rightValues = right as? JsonArray ?: return null
    val intersection = leftValues.filter { it in rightValues }
    return intersection.takeIf { it.isNotEmpty() }?.let(::JsonArray)
}

private fun combineSchemaDescriptions(left: JsonElement, right: JsonElement): JsonElement? {
    val leftText = (left as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val rightText = (right as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return JsonPrimitive(listOf(leftText, rightText).distinct().joinToString("\n\n"))
}

private fun summarizeAllOfBranch(branch: JsonElement): String = when (branch) {
    is JsonObject -> {
        val description = (branch["description"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        description?.takeIf { it.isNotBlank() } ?: branch.keys.sorted().joinToString(", ").ifBlank { "empty branch" }
    }

    else -> "non-object branch"
}

private fun mergeNumericBound(
    targetValue: JsonElement,
    siblingValue: JsonElement,
    chooseLarger: Boolean,
): JsonElement? {
    val targetNumber = (targetValue as? JsonPrimitive)?.content?.toBigDecimalOrNull() ?: return null
    val siblingNumber = (siblingValue as? JsonPrimitive)?.content?.toBigDecimalOrNull() ?: return null
    val comparison = targetNumber.compareTo(siblingNumber)
    return if ((chooseLarger && comparison >= 0) || (!chooseLarger && comparison <= 0)) {
        targetValue
    } else {
        siblingValue
    }
}

private fun mergePropertySchemas(targetValue: JsonElement?, siblingValue: JsonElement): JsonElement {
    val targetProperties = targetValue as? JsonObject ?: return siblingValue
    val siblingProperties = siblingValue as? JsonObject ?: return siblingValue
    val merged = targetProperties.toMutableMap()
    siblingProperties.forEach { (name, siblingSchema) ->
        val targetSchema = merged[name]
        merged[name] = if (targetSchema is JsonObject && siblingSchema is JsonObject) {
            mergeReferencedSchema(targetSchema, siblingSchema)
        } else {
            siblingSchema
        }
    }
    return JsonObject(merged)
}

private fun mergeRequiredNames(targetValue: JsonElement?, siblingValue: JsonElement): JsonElement {
    val targetRequired = targetValue as? JsonArray ?: return siblingValue
    val siblingRequired = siblingValue as? JsonArray ?: return siblingValue
    return JsonArray((targetRequired + siblingRequired).distinct())
}

private fun resolveLocalReference(documentRoot: JsonObject, reference: String): JsonElement? {
    if (reference == "#") return documentRoot
    if (!reference.startsWith("#/")) return null

    var current: JsonElement = documentRoot
    val pointer = reference.substring(2)
    for (encodedToken in pointer.split('/')) {
        val token = decodePointerToken(encodedToken) ?: return null
        current = when (current) {
            is JsonObject -> current[token]
            is JsonArray -> {
                val array = current
                token.toIntOrNull()?.let { index -> array.getOrNull(index) }
            }
            else -> null
        } ?: return null
    }
    return current
}

private fun decodePointerToken(token: String): String? {
    val decoded = StringBuilder(token.length)
    var index = 0
    while (index < token.length) {
        val char = token[index]
        if (char != '~') {
            decoded.append(char)
            index++
            continue
        }

        if (index + 1 >= token.length) return null
        when (token[index + 1]) {
            '0' -> decoded.append('~')
            '1' -> decoded.append('/')
            else -> return null
        }
        index += 2
    }
    return decoded.toString()
}
