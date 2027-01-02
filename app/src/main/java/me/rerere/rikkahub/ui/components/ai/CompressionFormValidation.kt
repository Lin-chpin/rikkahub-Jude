package me.rerere.rikkahub.ui.components.ai

import me.rerere.rikkahub.service.DEFAULT_FALLBACK_MODEL_CONTEXT_TOKENS
import me.rerere.rikkahub.service.modelContextSafetyTriggerTokens

private val triggerKilounits = Regex("[0-9]{1,7}(\\.[0-9]{1,3})?")

internal data class CompressionFormValidation(
    val manualContextTokens: Int?,
    val keepRecentMessages: Int?,
    val manualContextError: Boolean,
    val keepRecentError: Boolean,
    val triggerTokens: Int? = null,
    val triggerTokensError: Boolean = false,
    val maximumTrigger: Int? = null,
    val minimumTrigger: Int = 8_000,
) {
    val exceedsMaximum get() = triggerTokens != null && maximumTrigger != null && triggerTokens > maximumTrigger
    val isValid: Boolean get() = !manualContextError && !triggerTokensError && !keepRecentError
}

internal fun validateCompressionForm(
    keepRecentMessages: String,
    manualContextTokensK: String,
    triggerTokensK: String,
    minimumContextTokensK: Int = 16,
    minimumTriggerTokensK: Int = 8,
    chatModelWindow: Int? = null,
    usesChatModel: Boolean = true,
): CompressionFormValidation {
    fun positiveInteger(text: String, minimum: Int): Int? = text
        .takeIf { it.isNotEmpty() && it.all { char -> char in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it >= minimum }

    val manualContext = positiveInteger(manualContextTokensK, minimumContextTokensK)
        ?.takeIf { it <= Int.MAX_VALUE / 1000 }?.times(1000)
    val window = if (usesChatModel) listOfNotNull(manualContext, chatModelWindow).minOrNull()
        else chatModelWindow ?: DEFAULT_FALLBACK_MODEL_CONTEXT_TOKENS
    val maximum = window?.let(::modelContextSafetyTriggerTokens)
    val minimum = minOf(minimumTriggerTokensK * 1000, maximum ?: Int.MAX_VALUE)
    val triggerTokens = triggerTokensK.replace(',', '.')
        .takeIf(triggerKilounits::matches)
        ?.toBigDecimal()?.movePointRight(3)?.toPlainString()?.toIntOrNull()
    val keep = positiveInteger(keepRecentMessages, 1)
    return CompressionFormValidation(
        manualContextTokens = manualContext,
        keepRecentMessages = keep,
        manualContextError = manualContext == null,
        keepRecentError = keep == null,
        triggerTokens = triggerTokens,
        triggerTokensError = triggerTokens == null || triggerTokens < minimum || (maximum != null && triggerTokens > maximum),
        maximumTrigger = maximum,
        minimumTrigger = minimum,
    )
}

internal fun exactCompressionK(tokens: Int): String =
    tokens.toBigDecimal().movePointLeft(3).stripTrailingZeros().toPlainString()

internal fun initialCompressionContextTokensK(
    manualContextLength: Int?, suggestedContextTokens: Int?, forceManualEntry: Boolean,
): String = if (forceManualEntry) {
    suggestedContextTokens?.takeIf { it > 0 }?.let { (it / 1024).coerceAtLeast(1).toString() }.orEmpty()
} else manualContextLength?.let { (it / 1000).toString() }.orEmpty()

internal fun compressionContextPlaceholderK(usedTokens: Long): String =
    (usedTokens.coerceAtLeast(0) * 0.85 / 1000).toLong().coerceAtLeast(16).toString()
