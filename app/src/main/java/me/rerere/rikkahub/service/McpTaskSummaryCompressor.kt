package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.common.android.TaskSummaryError
import me.rerere.rikkahub.data.ai.prompts.COMPRESS_FACT_QUALITY_RULES
import me.rerere.rikkahub.data.ai.prompts.MCP_TASK_COMPRESS_PROMPT
import me.rerere.rikkahub.data.ai.prompts.MCP_TASK_SUMMARY_FORMAT
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.mcp.McpTaskDiagnostics
import me.rerere.rikkahub.data.mcp.clipAtSafeBoundary
import me.rerere.rikkahub.data.mcp.standaloneMcpTaskRecord
import me.rerere.rikkahub.data.mcp.withMcpTaskRecord
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.utils.applyPlaceholders
import kotlin.uuid.Uuid

internal class McpTaskSummaryJobs {
    private val running = mutableSetOf<Pair<Uuid, String>>()
    private val ids = MutableStateFlow<Set<String>>(emptySet())
    val taskIds = ids.asStateFlow()

    suspend fun runOnce(conversationId: Uuid, taskId: String, work: suspend () -> Unit): Result<Unit> {
        val key = conversationId to taskId
        synchronized(running) {
            if (!running.add(key)) return Result.success(Unit)
            ids.value = ids.value + taskId
        }
        return try {
            work()
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        } finally {
            synchronized(running) {
                running.remove(key)
                // One polling session can leave separate cards in several conversations.
                if (running.none { it.second == taskId }) ids.value = ids.value - taskId
            }
        }
    }
}

internal fun McpTaskRecord.withTaskSummary(text: String, edited: Boolean): McpTaskRecord {
    val summary = text.trim()
    require(summary.isNotEmpty()) { "请填写过程记忆" }
    return copy(
        summary = summary, summaryEdited = edited, summaryFailed = false,
        progressAfterSummary = emptyList(),
        archivedNotes = archivedNotes.takeLast(300).map { it.clipAtSafeBoundary(200) },
        archivedActions = archivedActions.takeLast(300).map { it.clipAtSafeBoundary(360) },
    )
}

internal class McpTaskSummaryStats {
    var inputLines = 0
    var batchCount = 0
    var rawLines = 0
    var outputLines = 0
    var outputChars = 0
    var recompressed = false
    var errorCategory = TaskSummaryError.UNKNOWN
    var committed = false
}

internal class StaleTaskRecord : IllegalStateException("任务记录已变化，摘要未保存")

internal suspend fun summarizeMcpTaskRecord(
    base: Conversation,
    taskId: String,
    expected: McpTaskRecord?,
    generate: suspend (McpTaskRecord, McpTaskSummaryStats) -> String,
    save: suspend ((Conversation) -> Conversation) -> Unit,
    report: (McpTaskRecord, Boolean, McpTaskSummaryStats) -> Unit,
    force: Boolean = false,
) {
    val task = base.standaloneMcpTaskRecord(taskId) ?: run {
        val stats = McpTaskSummaryStats().apply { errorCategory = TaskSummaryError.STALE_RECORD }
        if (expected != null) report(expected, false, stats)
        else DiagnosticLogStore.record(DiagnosticEventKind.MCP_POLLING, stats.diagnosticFields(false))
        throw StaleTaskRecord()
    }
    if (task.active || (expected != null && expected != task)) return
    if (!force && (task.summaryEdited || (expected == null && !task.summary.isNullOrBlank()))) return

    val stats = McpTaskSummaryStats()
    val result: Result<McpTaskRecord> = try {
        val text = generate(task, stats)
        if (text.isBlank()) stats.fail(TaskSummaryError.EMPTY_OUTPUT, "未生成有效的任务事件")
        Result.success(task.withTaskSummary(text, edited = false))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
    val updated = result.getOrElse { task.copy(summaryFailed = true) }
    val context = currentCoroutineContext()
    context.ensureActive()
    // The same compare-and-save protects both outcomes from overwriting edits or reviving a deleted card.
    try {
        save { latest ->
            context.ensureActive()
            if (latest.assistantId != base.assistantId || latest.standaloneMcpTaskRecord(taskId) != task) {
                throw StaleTaskRecord()
            }
            latest.withMcpTaskRecord(updated)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        context.ensureActive()
        stats.errorCategory = if (failure is StaleTaskRecord) TaskSummaryError.STALE_RECORD else TaskSummaryError.UNKNOWN
        report(task, false, stats)
        throw failure
    }
    stats.committed = true
    if (result.isSuccess) {
        val saved = checkNotNull(updated.summary)
        stats.outputLines = saved.lines().size
        stats.outputChars = saved.length
    }
    report(updated, result.isSuccess, stats)
    result.getOrThrow()
}

internal suspend fun ProviderManager.generateMcpTaskSummary(
    settings: Settings,
    record: McpTaskRecord,
    speakers: CompressionSpeakers,
    known: CompressionKnownContextData,
    chatModel: Model?,
    force: Boolean,
    stats: McpTaskSummaryStats,
): String {
    val generator by lazy { CompressionTextGenerator(this, settings, speakers, chatModel) }
    return compressMcpTask(record, speakers, known, force, stats) { generator.generateRecallPrompt(it) }
}

private val eventMarker = Regex("""^(?:\d+[、)）]|\d+[.．](?!\d)|[•*-])\s*(?=\S)""")
private val separator = Regex("""：|(?<!\d):|:(?!\d)""")
private val decoration = Regex("""(?:#.*|```.*|~~~.*|[-_*•\s]+|【[^】]+】|\[[^]]+])""")
private val openingLabel = Regex("""(?:标题|任务摘要|任务事件|过程记忆|精简过程记忆)(?:\s*[:：].*)?""")

private fun normalizeTaskEvents(text: String?): List<String> {
    val events = mutableListOf<StringBuilder>()
    for (line in cleanCompressionSummary(text.orEmpty()).lineSequence()) {
        val plain = line.replace("**", "").trim()
        if (plain.isEmpty() || decoration.matches(plain)) continue
        val marker = eventMarker.find(plain)
        val value = plain.drop(marker?.value?.length ?: 0).trim()
        if (value.isEmpty() || decoration.matches(value) || openingLabel.matches(value)) continue
        val colon = separator.find(value)?.range?.first
        if (colon == null && marker == null && events.isNotEmpty()) {
            events.last().append(' ').append(value)
            continue
        }
        val event = if (colon == null) value else {
            val name = value.take(colon).trim()
            val body = value.drop(colon + 1).trim()
            if (body.isEmpty()) continue
            if (name.isEmpty()) body else "$name：$body"
        }
        events.add(StringBuilder("- ").append(event))
    }
    return events.map { it.toString() }
}

private fun McpTaskSummaryStats.fail(category: TaskSummaryError, message: String): Nothing {
    errorCategory = category
    error(message)
}

internal suspend fun compressMcpTask(
    record: McpTaskRecord,
    speakers: CompressionSpeakers,
    known: CompressionKnownContextData,
    force: Boolean = false,
    stats: McpTaskSummaryStats = McpTaskSummaryStats(),
    generate: suspend (String) -> String?,
): String {
    val material = record.summaryMaterial(speakers.assistantName, force)
    stats.inputLines = material.inputLines
    stats.batchCount = material.batches.size
    if (material.batches.isEmpty()) stats.fail(TaskSummaryError.EMPTY_MATERIAL, "任务还没有可压缩的内容")

    suspend fun summarize(content: String, intermediate: Boolean, instructions: String = ""): String {
        val scope = if (intermediate) "本轮是分段提炼，完整保留本段各阶段的进展，便于全局合并。"
            else "本轮是最终整理，按时间线合并去重，完整保留从开头到结局的主线。"
        var source = content
        var rejectedLength = Int.MAX_VALUE
        while (true) {
            currentCoroutineContext().ensureActive()
            val prompt = MCP_TASK_COMPRESS_PROMPT.applyPlaceholders(
                "speaker_rules" to speakers.rules(),
                "fact_quality_rules" to COMPRESS_FACT_QUALITY_RULES,
                "content" to source,
            ) + "\n\n" + known.promptSection + "\n\n" + instructions + "\n" + MCP_TASK_SUMMARY_FORMAT + "\n" + scope
            val text = try {
                generate(prompt)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!failure.isCompressionContextLimit()) {
                    stats.errorCategory = TaskSummaryError.PROVIDER_ERROR
                    throw failure
                }
                // Never feed an equally large, repeatedly rejected merge back into the same split.
                val halves = if (source.length < rejectedLength) source.splitTaskBatch() else null
                if (halves == null) {
                    stats.errorCategory = TaskSummaryError.CONTEXT_LIMIT
                    throw failure
                }
                stats.recompressed = true
                rejectedLength = source.length
                val first = summarize(halves.first, true, instructions)
                val second = summarize(halves.second, true, instructions)
                source = "$first\n$second"
                continue
            }
            val events = normalizeTaskEvents(text)
            stats.rawLines = events.size
            if (events.isEmpty()) stats.fail(TaskSummaryError.EMPTY_OUTPUT, "未生成有效的任务事件")
            return events.distinct().joinToString("\n")
        }
    }

    var batches = material.batches
    while (batches.size > 1) {
        batches = mergeTaskSegments(batches.map { summarize(it, intermediate = true) })
    }
    val draft = summarize(batches.single(), intermediate = false)
    val hits = detectSummaryMemoryOverlaps(draft, known.dedupeTargets)
    if (hits.isEmpty()) return draft
    stats.recompressed = true
    val cleaned = summarize(draft, intermediate = false, instructions = compressionAuditInstructions(hits))
    if (detectSummaryMemoryOverlaps(cleaned, known.dedupeTargets).isNotEmpty()) {
        stats.fail(TaskSummaryError.MEMORY_OVERLAP, "摘要与记忆重合，未保存")
    }
    return cleaned
}

internal fun McpTaskSummaryStats.diagnosticFields(success: Boolean): Map<DiagnosticField, DiagnosticValue> = buildMap {
    put(DiagnosticField.STAGE, DiagnosticValue.EnumValue(
        if (success) "task_summary_compressed" else "task_summary_failed"
    ))
    if (!success) put(DiagnosticField.ERROR_CATEGORY, DiagnosticValue.EnumValue(errorCategory.code))
    put(DiagnosticField.TASK_SUMMARY_COMPRESSED, DiagnosticValue.BooleanValue(success))
    put(DiagnosticField.TASK_SUMMARY_INPUT_LINES, DiagnosticValue.NumberValue(inputLines.toLong()))
    put(DiagnosticField.TASK_SUMMARY_BATCH_COUNT, DiagnosticValue.NumberValue(batchCount.toLong()))
    put(DiagnosticField.TASK_SUMMARY_RAW_LINES, DiagnosticValue.NumberValue(rawLines.toLong()))
    put(DiagnosticField.TASK_SUMMARY_OUTPUT_LINES, DiagnosticValue.NumberValue(outputLines.toLong()))
    put(DiagnosticField.TASK_SUMMARY_OUTPUT_CHARS, DiagnosticValue.NumberValue(outputChars.toLong()))
    put(DiagnosticField.TASK_SUMMARY_RECOMPRESSED, DiagnosticValue.BooleanValue(recompressed))
}

internal fun reportTaskSummary(id: Uuid, record: McpTaskRecord, success: Boolean, stats: McpTaskSummaryStats) {
    DiagnosticLogStore.record(DiagnosticEventKind.MCP_POLLING, stats.diagnosticFields(success))
    if (stats.committed) McpTaskDiagnostics.onSummary?.invoke(id, record, success)
}
