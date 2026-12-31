package me.rerere.ai.provider

import kotlinx.serialization.json.JsonPrimitive

private val gptModelId = Regex(
    """(?:[a-z0-9][a-z0-9._-]*/)*gpt-([1-9][0-9]*)(?:\.(0|[1-9][0-9]*))?""" +
        """(?:-[a-z0-9]+)*(?::[a-z0-9]+(?:-[a-z0-9]+)*)?""",
    RegexOption.IGNORE_CASE,
)

/** 仅按请求中的模型 ID 判断是否为 GPT-6.2 及以上版本，无法识别时保留原有行为。 */
fun supportsGptPromptCache(modelId: String): Boolean {
    val (majorText, minorText) = gptModelId.matchEntire(modelId)?.destructured ?: return false
    val major = majorText.toIntOrNull() ?: return false
    val minor = minorText.ifEmpty { "0" }.toIntOrNull() ?: return false
    return major > 6 || (major == 6 && minor >= 2)
}

// Custom fields are applied last, in order, by mergeCustomBody.
fun usesGptChatPrefix(modelId: String, customBody: List<CustomBody>, responses: Boolean): Boolean {
    if (customBody.any { if (responses) it.key == "input" || it.key == "instructions" else it.key == "messages" }) {
        return false
    }
    val override = customBody.lastOrNull { it.key == "model" }
    val id = if (override == null) modelId else (override.value as? JsonPrimitive)?.content ?: return false
    return supportsGptPromptCache(id)
}
