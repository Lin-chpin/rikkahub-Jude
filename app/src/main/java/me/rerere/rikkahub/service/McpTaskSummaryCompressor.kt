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
import me.rerere.rikkahub.data.ai.prompts.COMPRESS_FACT_QUALITY_RULES
import me.rerere.rikkahub.data.ai.prompts.MCP_TASK_COMPRESS_PROMPT
import me.rerere.rikkahub.data.ai.prompts.MCP_TASK_SUMMARY_FORMAT
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.mcp.McpTaskDiagnostics
import me.rerere.rikkahub.data.mcp.actionTitle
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
    require(summary.length in 1..2000) { "请填写 1–2000 字的过程记忆" }
    return copy(
        summary = summary, summaryEdited = edited, summaryFailed = false,
        progressAfterSummary = emptyList(), archivedNotes = emptyList(), archivedActions = emptyList(),
    )
}

internal suspend fun summarizeMcpTaskRecord(
    base: Conversation,
    taskId: String,
    expected: McpTaskRecord?,
    generate: suspend (McpTaskRecord) -> String,
    save: suspend ((Conversation) -> Conversation) -> Unit,
    report: (McpTaskRecord, Boolean) -> Unit,
) {
    val task = checkNotNull(base.standaloneMcpTaskRecord(taskId)) { "任务记录不存在" }
    if (task.active || task.summaryEdited) return
    if (expected != null && expected != task) return
    if (expected == null && !task.summary.isNullOrBlank()) return

    val result: Result<McpTaskRecord> = try {
        Result.success(task.withTaskSummary(generate(task), edited = false))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
    val updated = result.getOrElse { task.copy(summaryFailed = true) }
    val context = currentCoroutineContext()
    context.ensureActive()
    // The same compare-and-save protects both outcomes from overwriting edits or reviving a deleted card.
    save { latest ->
        context.ensureActive()
        check(latest.assistantId == base.assistantId && latest.standaloneMcpTaskRecord(taskId) == task) {
            "任务记录已变化，摘要未保存"
        }
        latest.withMcpTaskRecord(updated)
    }
    report(updated, result.isSuccess)
    result.getOrThrow()
}

internal suspend fun ProviderManager.generateMcpTaskSummary(
    settings: Settings,
    record: McpTaskRecord,
    speakers: CompressionSpeakers,
    known: CompressionKnownContextData,
    chatModel: Model?,
): String {
    val generator = CompressionTextGenerator(this, settings, speakers, chatModel)
    return compressMcpTask(record, speakers, known, generator::generateRecallPrompt)
}

private val eventLine = Regex("""^(?:(?:\d+[、)）.．]|[•*-])\s*)?([^：:\n]{1,64})[：:]\s*(.+)$""")

private fun normalizeTaskEvents(text: String?): String {
    val events = text.orEmpty().lineSequence().mapNotNull { line ->
        val match = eventLine.matchEntire(line.trim()) ?: return@mapNotNull null
        val name = match.groupValues[1].trim()
        val body = match.groupValues[2].trim()
        if (name.isEmpty() || body.isEmpty()) null else "- $name：$body"
    }.distinct().take(8).toList()
    check(events.isNotEmpty()) { "未生成有效的任务事件" }
    return events.joinToString("\n").also { check(it.length <= 2000) { "任务摘要过长" } }
}

internal suspend fun compressMcpTask(
    record: McpTaskRecord,
    speakers: CompressionSpeakers,
    known: CompressionKnownContextData,
    generate: suspend (String) -> String?,
): String {
    // Detail fields are for local inspection only. Never replay arguments or tool output to the summarizer.
    val material = sequence {
        yieldAll(record.archivedNotes)
        record.rollingNotes.forEach { yield(it.take(100)) }
        yieldAll(record.archivedActions)
        record.steps.forEach { yield(it.actionTitle(speakers.assistantName)) }
    }.filter { it.isNotBlank() }

    suspend fun summarize(content: String, instructions: String = ""): String {
        val prompt = MCP_TASK_COMPRESS_PROMPT.applyPlaceholders(
            "speaker_rules" to speakers.rules(),
            "fact_quality_rules" to COMPRESS_FACT_QUALITY_RULES,
            "content" to content,
        ) + "\n\n" + known.promptSection + "\n\n" + instructions + "\n" + MCP_TASK_SUMMARY_FORMAT
        return normalizeTaskEvents(generate(prompt))
    }

    // Each intermediate result is capped at 2000 characters, so every merge pass reduces the batch count.
    suspend fun summarizeSegments(lines: Sequence<String>): String {
        val segments = mutableListOf<String>()
        val chunk = StringBuilder()
        for (line in lines) {
            if (chunk.isNotEmpty() && chunk.length + 1 + line.length > 12_000) {
                segments += summarize(chunk.toString())
                chunk.clear()
            }
            if (chunk.isNotEmpty()) chunk.append('\n')
            chunk.append(line)
        }
        check(chunk.isNotEmpty()) { "任务还没有可压缩的内容" }
        segments += summarize(chunk.toString())
        return segments.singleOrNull() ?: summarizeSegments(segments.asSequence())
    }

    val draft = summarizeSegments(material)
    val hits = detectSummaryMemoryOverlaps(draft, known.dedupeTargets)
    if (hits.isEmpty()) return draft
    val cleaned = summarize(draft, compressionAuditInstructions(hits))
    check(detectSummaryMemoryOverlaps(cleaned, known.dedupeTargets).isEmpty()) { "摘要与记忆重合，未保存" }
    return cleaned
}

internal fun reportTaskSummary(id: Uuid, record: McpTaskRecord, success: Boolean) {
    DiagnosticLogStore.record(DiagnosticEventKind.MCP_POLLING, mapOf(
        DiagnosticField.STAGE to DiagnosticValue.EnumValue(
            if (success) "task_summary_compressed" else "task_summary_failed"
        ),
        DiagnosticField.TASK_SUMMARY_COMPRESSED to DiagnosticValue.BooleanValue(success),
    ))
    McpTaskDiagnostics.onSummary?.invoke(id, record, success)
}
