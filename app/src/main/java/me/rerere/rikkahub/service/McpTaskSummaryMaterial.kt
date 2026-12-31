package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.mcp.timedActionTitle

private const val MAX_BATCH_CHARS = 8_000
private const val MAX_BATCH_LINES = 100
private const val PREVIOUS = "【已有前段记录（供衔接，勿遗漏后段）】"
private const val NOTES = "【阶段笔记（按时间从早到晚）】"
private const val ACTIONS = "【工具动作与发言（按时间从早到晚，带 HH:mm 时间）】"
private const val SEGMENTS = "【分段记录（按素材顺序）】"

internal data class McpTaskMaterial(val batches: List<String>, val inputLines: Int)

internal fun McpTaskRecord.summaryMaterial(assistantName: String, force: Boolean): McpTaskMaterial {
    fun List<String>.facts() = flatMap { it.lines() }.map { it.trim() }.filter { it.isNotEmpty() }

    // Legacy cards have no archive after a successful summary. Never replay arguments or raw tool output.
    val previous = if (force && archivedNotes.none { it.isNotBlank() }) listOfNotNull(summary).facts() else emptyList()
    val notes = (archivedNotes + rollingNotes).facts()
    val actions = (archivedActions + steps.map { it.timedActionTitle(assistantName) }).facts()
    val batches = SummaryBatches()
    previous.forEach { batches.add(PREVIOUS, it) }

    // Older notes have no timestamps. Sample both ordered streams proportionally without inventing times.
    var n = 0
    var a = 0
    while (n < notes.size || a < actions.size) {
        if (a == actions.size || n < notes.size && n.toLong() * actions.size <= a.toLong() * notes.size) {
            batches.add(NOTES, notes[n++])
        } else {
            batches.add(ACTIONS, actions[a++])
        }
    }
    return McpTaskMaterial(batches.finish(), previous.size + notes.size + actions.size)
}

internal fun mergeTaskSegments(segments: List<String>): List<String> {
    val batches = SummaryBatches()
    segments.forEach { segment -> segment.lineSequence().forEach { batches.add(SEGMENTS, it) } }
    val merged = batches.finish()
    // A verbose model can expand every round. Let the final request see all segments once.
    return if (merged.size < segments.size) merged else
        listOf(segments.joinToString("\n", prefix = "$SEGMENTS\n"))
}

private fun String.safeBoundary(index: Int): Int =
    if (index in 1 until length && this[index].isLowSurrogate() && this[index - 1].isHighSurrogate())
        index - 1 else index

private val sectionHeaders = setOf(PREVIOUS, NOTES, ACTIONS, SEGMENTS)

internal fun String.splitTaskBatch(): Pair<String, String>? {
    // Keep a section label attached to its facts, even when the only fact is one long line.
    val header = substringBefore('\n').takeIf { it in sectionHeaders }?.plus("\n").orEmpty()
    val body = drop(header.length)
    val middle = body.length / 2
    val boundary = body.indices.asSequence()
        .filter { body[it] == '\n' && it > 0 && it < body.lastIndex }
        .filter { i -> sectionHeaders.none { body.startsWith(it, i - it.length) } }
        .minByOrNull { kotlin.math.abs(it - middle) }
    if (boundary != null) {
        val left = take(header.length + boundary)
        val right = body.substring(boundary + 1)
        val label = if (right.substringBefore('\n') in sectionHeaders) null else
            left.lineSequence().lastOrNull { it in sectionHeaders }
        return left to (label?.plus("\n").orEmpty() + right)
    }
    val cut = body.safeBoundary(middle)
    if (cut == 0) return null
    return header + body.take(cut) to header + body.substring(cut)
}

private class SummaryBatches {
    private val result = mutableListOf<String>()
    private val sections = linkedMapOf<String, MutableList<String>>()
    private var chars = 0
    private var lines = 0

    fun add(header: String, text: String) {
        val capacity = MAX_BATCH_CHARS - header.length - 1
        var start = 0
        while (start < text.length) {
            val end = text.safeBoundary(start + minOf(capacity, text.length - start))
            addLine(header, text.substring(start, end))
            start = end
        }
    }

    private fun addLine(header: String, text: String) {
        val newHeader = header !in sections
        val extra = if (newHeader) header.length + 1 else 0
        if (chars + (if (lines == 0) 0 else 1) + extra + text.length > MAX_BATCH_CHARS ||
            lines + 1 + (if (newHeader) 1 else 0) > MAX_BATCH_LINES
        ) flush()
        val group = sections.getOrPut(header) {
            chars += header.length + if (lines == 0) 0 else 1
            lines++
            mutableListOf()
        }
        group += text
        chars += text.length + 1
        lines++
    }

    fun finish(): List<String> {
        flush()
        return result
    }

    private fun flush() {
        if (sections.isEmpty()) return
        result += sections.entries.joinToString("\n") { (label, entries) ->
            label + "\n" + entries.joinToString("\n")
        }
        sections.clear()
        chars = 0
        lines = 0
    }
}
