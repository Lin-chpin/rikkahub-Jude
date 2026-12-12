package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal fun JsonObject.positiveTokenLimit(vararg keys: String): Int? =
    keys.firstNotNullOfOrNull { key ->
        (this[key] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
    }
