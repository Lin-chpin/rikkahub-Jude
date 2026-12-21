package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import me.rerere.ai.util.HttpException

internal const val COMPRESSION_FACT_INPUT_TOKENS = 108_800
internal const val MIN_COMPRESSION_FACT_INPUT_TOKENS = 16_000

internal data class CompressionRequest(
    val content: String,
    val targetTokens: Int?,
    val additionalContext: String,
    val requiredInstructions: String = "",
)

internal fun existingCompressionSummary(summary: String?, range: String): String =
    summary?.takeIf { it.isNotBlank() }?.let {
        "Existing rolling summary (approx. ${estimateCompressionTokens(it)} tokens; covers $range):\n$it\n\n"
    }.orEmpty()

internal fun factExtractionRequest(content: String, budget: Int, additional: String) = CompressionRequest(
    content = content,
    targetTokens = null,
    additionalContext = additional,
    requiredInstructions = """
        Extract compact, objective fact notes from this block, not a narrative conversation summary.
        Keep date anchors, key events, relationship changes, preferences, constraints, decisions and open states.
        Preserve evidence of corrections and superseded information for a later global reconciliation.
        Do not force these notes into the user's final summary size. Output only high-density dated notes.
        User instructions: $additional
    """.trimIndent(),
)

private val REPORTED_CONTEXT_LIMIT = Regex(
    """\b(?:maximum\s+context\s+length\s+is|context[\s_]+window\s*(?:of|is|:|=)|""" +
        """max(?:imum)?\s+(?:input\s+)?tokens?(?:\s+limit)?\s*(?:is|of|:|=))\s*""" +
        """([0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?![0-9]|,[0-9,]|\.[0-9]|[a-z])""",
    RegexOption.IGNORE_CASE,
)
private val EXPLICIT_INPUT_TOKEN_LIMIT = Regex("""\bmax(?:imum)?\s+input\s+tokens?\b""")
private val EXPLICIT_OUTPUT_TOKEN_LIMIT = Regex(
    """(?:\b|_)(?:output|completion)[ _-]+(?:tokens?|length|limit)(?:\b|_)|\bmax_tokens\b"""
)

internal fun Throwable.extractReportedContextLimitTokens(): Int? {
    val seen = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && seen.add(current)) {
        REPORTED_CONTEXT_LIMIT.findAll(current.message.orEmpty()).forEach { match ->
            match.groupValues[1].replace(",", "").toIntOrNull()
                ?.takeIf { it in 4_096..10_000_000 }?.let { return it }
        }
        current = current.cause
    }
    return null
}

internal fun Throwable.isCompressionContextLimit(): Boolean {
    if (this is CancellationException) return false
    val seen = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && seen.add(current)) {
        if (current is CancellationException) return false
        if (current is HttpException && current.statusCode != null && current.statusCode !in setOf(400, 413, 422)) {
            return false
        }
        val message = current.message.orEmpty().lowercase()
        val code = (current as? HttpException)?.providerCode.orEmpty().lowercase()
        if (listOf("context_length", "maximum context", "context window", "context_window")
                .any { it in message || it in code }) return true
        if (EXPLICIT_INPUT_TOKEN_LIMIT.containsMatchIn(message)) return true
        if (!EXPLICIT_OUTPUT_TOKEN_LIMIT.containsMatchIn("$message $code") &&
            listOf("too many tokens", "token limit").any { it in message || it in code }
        ) return true
        current = current.cause
    }
    return false
}

internal fun foldGiantCompressionMessage(text: String, budget: Int): String {
    if (estimateCompressionTokens(text) <= budget) return text
    val marker = "\n[Middle of oversized message omitted; beginning and end retained]\n"
    val sideBudget = ((budget - estimateCompressionTokens(marker)) / 2).coerceAtLeast(1)
    val head = splitCompressionInput(text, sideBudget).first()
    val tail = splitCompressionInput(text.reversed(), sideBudget).first().reversed()
    return head + marker + tail
}

internal fun compressionFactBlocks(
    messages: List<String>,
    budget: Int,
    additional: String,
    estimate: (CompressionRequest) -> Int,
    legacyFold: Boolean,
): List<String> {
    val blocks = mutableListOf<String>()
    var current = ""
    for (message in messages) {
        val folded = if (legacyFold) foldGiantCompressionMessage(message, budget / 2) else message
        val combined = if (current.isEmpty()) folded else "$current\n\n$folded"
        if (estimate(factExtractionRequest(combined, budget, additional)) <= budget) {
            current = combined
        } else {
            if (current.isNotEmpty()) blocks += current
            val pieces = splitCompressionInput(folded, budget) {
                estimate(factExtractionRequest(it, budget, additional))
            }
            blocks += pieces.dropLast(1)
            current = pieces.last()
        }
    }
    if (current.isNotEmpty()) blocks += current
    return blocks.ifEmpty { listOf("") }
}

internal fun splitCompressionInput(
    text: String,
    budget: Int,
    estimate: (String) -> Int = ::estimateCompressionTokens,
): List<String> {
    require(budget > 0)
    check(estimate("") < budget) { "Compression template leaves no room for content" }
    val result = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        var low = start + 1
        var high = minOf(text.length.toLong(), start.toLong() + budget.toLong() * 4).toInt()
        var end = start
        while (low <= high) {
            val mid = low + (high - low) / 2
            if (estimate(text.substring(start, mid)) <= budget) {
                end = mid
                low = mid + 1
            } else high = mid - 1
        }
        if (end > start && end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        check(end > start) { "Compression input budget too small for a Unicode character" }
        result += text.substring(start, end)
        start = end
    }
    return result.ifEmpty { listOf("") }
}
