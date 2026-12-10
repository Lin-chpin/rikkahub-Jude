package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal data class ConversationCompressionResult(
    val summary: String,
    val path: String,
    val calls: Int,
    val inputTokens: Long,
    val firstSummaryTokens: Int,
    val refined: Boolean,
) {
    fun diagnosticDetails(): String = "path=$path calls=$calls inputTokens=$inputTokens " +
        "firstSummaryTokens=$firstSummaryTokens refined=$refined finalSummaryTokens=${estimateCompressionTokens(summary)}"
}

internal class ConversationCompressionWorkflow(
    private val estimateInput: (CompressionRequest) -> Int = {
        estimateCompressionTokens(it.content + "\n" + it.additionalContext + "\n" + it.requiredInstructions)
    },
    private val generate: suspend (CompressionRequest) -> String?,
) {
    suspend fun compress(
        messageTexts: List<String>,
        previousSummary: String?,
        previousSummaryRange: String,
        targetTokens: Int,
        additionalInstructions: String,
        knownContext: String = "",
    ): ConversationCompressionResult {
        val calls = AtomicInteger()
        val inputTokens = AtomicLong()
        val semaphore = Semaphore(2)
        fun guarded(value: CompressionRequest) = value.copy(requiredInstructions =
            listOf(value.requiredInstructions, knownContext).filter { it.isNotBlank() }.joinToString("\n\n"))
        fun estimate(value: CompressionRequest) = estimateInput(guarded(value))
        suspend fun request(value: CompressionRequest): String? = semaphore.withPermit {
            calls.incrementAndGet()
            inputTokens.addAndGet(estimate(value).toLong())
            generate(guarded(value))?.let(::cleanCompressionSummary)?.takeIf { it.isNotBlank() }
        }
        val existing = existingCompressionSummary(previousSummary, previousSummaryRange)
        val additional = "Reconcile old and new information into one current summary.\n$additionalInstructions"
        val direct = CompressionRequest(existing + "New messages:\n" + messageTexts.joinToString("\n\n"), null, additional)
        val sourceTokens = estimateCompressionTokens(direct.content)
        var path = "direct"
        var candidate: String? = null
        // Model/endpoint window metadata is unavailable here. Let the actual endpoint accept large inputs
        // before using a lossy fallback; a fixed threshold would penalize large-context compression models.
        try {
            candidate = request(direct) ?: error("Failed to generate compressed summary")
        } catch (error: Exception) {
            if (!error.isCompressionContextLimit()) throw error
        }
        if (candidate == null) {
            path = "two_stage"
            val safeBudget = AtomicInteger(COMPRESSION_FACT_INPUT_TOKENS)
            suspend fun extract(text: String, budget: Int): List<String> {
                val blockBudget = minOf(budget, safeBudget.get())
                val chunks = splitCompressionInput(text, blockBudget) {
                    estimate(factExtractionRequest(it, blockBudget, additionalInstructions))
                }
                return chunks.flatMap { chunk ->
                    try {
                        listOf(request(factExtractionRequest(chunk, blockBudget, additionalInstructions))
                            ?: error("Failed to extract compression facts"))
                    } catch (error: Exception) {
                        if (!error.isCompressionContextLimit() || blockBudget <= MIN_COMPRESSION_FACT_INPUT_TOKENS) throw error
                        val smaller = maxOf(MIN_COMPRESSION_FACT_INPUT_TOKENS, blockBudget / 2)
                        safeBudget.updateAndGet { minOf(it, smaller) }
                        extract(chunk, smaller)
                    }
                }
            }
            // Only failed blocks are retried; successful dated notes are never rolled through later history blocks.
            val blocks = compressionFactBlocks(messageTexts, COMPRESSION_FACT_INPUT_TOKENS,
                additionalInstructions, ::estimate)
            val notes = coroutineScope {
                blocks.map { block -> async { extract(block, COMPRESSION_FACT_INPUT_TOKENS) } }.awaitAll().flatten()
            }
            val notesInput = existing + "Dated fact notes in chronological order:\n" + notes.joinToString("\n\n")
            val finalRequest = CompressionRequest(notesInput, null, additional,
                    "Produce the single final summary from all dated notes. Reconcile the full timeline, " +
                        "remove superseded or stale details, and preserve stable facts and current open state. " +
                        "Follow the user's preferred language and format.")
            candidate = request(finalRequest) ?: error("Failed to summarize compression facts")
        }
        val first = checkNotNull(candidate)
        val estimated = estimateCompressionTokens(first)
        val refine = estimated > 6000 && estimated.toLong() * 100 > sourceTokens.toLong() * 35
        val refined = if (refine) {
            try {
                request(CompressionRequest(first, null, additional, """
                    The current summary is approximately $estimated tokens, excessively long relative to $sourceTokens input tokens.
                    Make it substantially more compact, preserving complete statements and its language.
                    Remove outdated minor events, greetings, repetition and low-value details first.
                    Preserve stable facts, important agreements, key decisions and current unresolved state.
                """.trimIndent()))
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                // The first valid summary is still usable when the optional refinement request fails.
                null
            }
        } else null
        val result = refined?.takeIf { estimateCompressionTokens(it) < estimated } ?: first
        return ConversationCompressionResult(result, path, calls.get(), inputTokens.get(), estimated, refine)
    }
}
