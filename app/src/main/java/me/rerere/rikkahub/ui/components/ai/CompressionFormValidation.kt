package me.rerere.rikkahub.ui.components.ai

internal data class CompressionFormValidation(
    val triggerTokens: Int?,
    val keepRecentMessages: Int?,
    val triggerError: Boolean,
    val keepRecentError: Boolean,
) {
    val isValid: Boolean get() = !triggerError && !keepRecentError
}

internal fun validateCompressionForm(
    autoCompress: Boolean,
    triggerTokensK: String,
    keepRecentMessages: String,
    compressNow: Boolean,
): CompressionFormValidation {
    fun positiveInteger(text: String, minimum: Int): Int? = text
        .takeIf { it.isNotEmpty() && it.all { char -> char in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it >= minimum }

    val trigger = positiveInteger(triggerTokensK, 1)
        ?.takeIf { it <= Int.MAX_VALUE / 1000 }
        ?.times(1000)
    val keep = positiveInteger(keepRecentMessages, 1)
    return CompressionFormValidation(
        triggerTokens = trigger,
        keepRecentMessages = keep,
        triggerError = (autoCompress || triggerTokensK.isNotEmpty()) && trigger == null,
        keepRecentError = (autoCompress || compressNow || keepRecentMessages.isNotEmpty()) && keep == null,
    )
}

// Round legacy non-k thresholds upward so displaying them never causes earlier compression.
internal fun compressionTriggerTokensK(triggerTokens: Int?): String = triggerTokens?.let {
    ((it.toLong() + 999) / 1000).toString()
}.orEmpty()
