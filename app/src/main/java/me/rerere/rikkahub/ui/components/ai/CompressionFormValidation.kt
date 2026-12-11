package me.rerere.rikkahub.ui.components.ai

internal data class CompressionFormValidation(
    val manualContextTokens: Int?,
    val keepRecentMessages: Int?,
    val manualContextError: Boolean,
    val keepRecentError: Boolean,
) {
    val isValid: Boolean get() = !manualContextError && !keepRecentError
}

internal fun validateCompressionForm(
    keepRecentMessages: String,
    manualContextTokensK: String,
    showManualContextField: Boolean,
    minimumContextTokensK: Int = 16,
    manualContextRequired: Boolean = false,
): CompressionFormValidation {
    fun positiveInteger(text: String, minimum: Int): Int? = text
        .takeIf { it.isNotEmpty() && it.all { char -> char in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it >= minimum }

    val manualContext = if (showManualContextField) {
        positiveInteger(manualContextTokensK, minimumContextTokensK)
            ?.takeIf { it <= Int.MAX_VALUE / 1000 }
            ?.times(1000)
    } else null
    val keep = positiveInteger(keepRecentMessages, 1)
    return CompressionFormValidation(
        manualContextTokens = manualContext,
        keepRecentMessages = keep,
        manualContextError = showManualContextField && (manualContextRequired || manualContextTokensK.isNotEmpty()) && manualContext == null,
        keepRecentError = keep == null,
    )
}

internal fun initialCompressionContextTokensK(
    manualContextLength: Int?, suggestedContextTokens: Int?, forceManualEntry: Boolean,
): String = if (forceManualEntry) {
    suggestedContextTokens?.takeIf { it > 0 }?.let { (it / 1024).coerceAtLeast(1).toString() }.orEmpty()
} else manualContextLength?.let { (it / 1000).toString() }.orEmpty()

internal fun compressionContextPlaceholderK(usedTokens: Long): String =
    (usedTokens.coerceAtLeast(0) * 0.85 / 1000).toLong().coerceAtLeast(16).toString()
