package me.rerere.rikkahub.service

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.prompts.VOICE_CALL_SUMMARY_FORMAT
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.CompressionTimeMode
import me.rerere.rikkahub.data.model.instructions
import me.rerere.rikkahub.data.voice.AudioTranscriptCache
import kotlin.time.Clock

// A dot between digits belongs to a date or decimal, not a list marker.
private val callEventMarker = Regex("""^(?:\d+[、)）]|\d+[.．](?!\d)|•|\*\s|-\s)\s*(?=\S)""")

private fun String.normalizeCallSummary(): String = lineSequence()
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .joinToString("\n") { it.replaceFirst(callEventMarker, "- ") }

internal suspend fun ProviderManager.generateVoiceCallSummary(
    context: Context,
    settings: Settings,
    messages: List<UIMessage>,
    speakers: CompressionSpeakers,
    known: CompressionKnownContextData,
    chatModel: Model?,
    timeMode: CompressionTimeMode = CompressionTimeMode.REAL_TIME,
): String {
    val generator = CompressionTextGenerator(this, settings, speakers, chatModel)
    return compressVoiceCall(
        messages, speakers, known, timeMode,
        audioTranscriptResolver = { AudioTranscriptCache.getTranscriptSync(context, it) },
        generate = generator::generatePrompt,
    )
}

internal suspend fun compressVoiceCall(
    messages: List<UIMessage>,
    speakers: CompressionSpeakers,
    known: CompressionKnownContextData,
    timeMode: CompressionTimeMode = CompressionTimeMode.REAL_TIME,
    audioTranscriptResolver: (String) -> String? = { null },
    generate: suspend (String) -> String?,
): String {
    val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
    val transcript = renderConversationCompressionMessages(
        messages, today, speakers, timeMode,
        audioTranscriptResolver = audioTranscriptResolver,
        render = ::VoiceTranscriptEntry,
    )
    check(transcript.isNotEmpty()) { "通话记录没有可压缩的对话内容" }

    fun prompt(content: String, instructions: String) =
        renderVoiceCallCompressionPrompt(speakers, content, known.promptSection, listOf(instructions, timeMode.instructions()).filter(String::isNotBlank).joinToString("\n\n"))

    suspend fun summarize(content: String, task: String): String {
        val result = generate(prompt(content, "$task\n$VOICE_CALL_SUMMARY_FORMAT"))
        return checkNotNull(result?.takeIf { it.isNotBlank() }) { "未生成通话摘要" }
            .normalizeCallSummary()
    }

    val draft = try {
        summarize(transcript.renderTranscript(), "总结整通通话。")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (!error.isCompressionContextLimit()) throw error
        val semaphore = Semaphore(2)
        fun factPrompt(request: CompressionRequest) = prompt(request.content, request.requiredInstructions)
        val instructions = "保留本通话片段的说话人、日期和截图识别结果，以便全局合并。"
        fun blocks(entries: List<VoiceTranscriptEntry>, budget: Int) = entries.splitForFacts(budget) {
            estimateCompressionTokens(factPrompt(factExtractionRequest(it, budget, instructions)))
        }
        val notes = extractFactBlocks(
            blocks = blocks(transcript, COMPRESSION_FACT_INPUT_TOKENS),
            additionalInstructions = instructions,
            request = { request -> semaphore.withPermit { generate(factPrompt(request))?.takeIf { it.isNotBlank() } } },
            render = { it.renderTranscript() },
            split = ::blocks,
        )
        summarize(notes.joinToString("\n\n"), "按时间顺序合并同一通话的全部事实笔记，串联因果，消解重复和前后更正。")
    }

    val hits = detectSummaryMemoryOverlaps(draft, known.dedupeTargets)
    if (hits.isEmpty()) return draft
    val cleaned = summarize(draft, "修订通话摘要初稿。\n" + compressionAuditInstructions(hits))
    return recordSummaryRewrite("voice_call", cleaned, known.dedupeTargets)
}

private data class VoiceTranscriptEntry(val header: String, val body: String)

private fun List<VoiceTranscriptEntry>.renderTranscript() = joinToString("\n\n") { it.header + it.body }

private fun List<VoiceTranscriptEntry>.splitForFacts(
    budget: Int,
    estimate: (String) -> Int,
): List<List<VoiceTranscriptEntry>> = buildList {
    if (estimate(this@splitForFacts.renderTranscript()) <= budget) {
        add(this@splitForFacts)
        return@buildList
    }
    var current = mutableListOf<VoiceTranscriptEntry>()
    for (entry in this@splitForFacts) {
        val parts = if (estimate(entry.header + entry.body) <= budget) listOf(entry.body) else {
            splitCompressionInput(entry.body, budget) { estimate(entry.header + it) }
        }
        for (body in parts) {
            val piece = entry.copy(body = body)
            if (current.isNotEmpty() && estimate((current + piece).renderTranscript()) > budget) {
                add(current)
                current = mutableListOf()
            }
            current.add(piece)
        }
    }
    if (current.isNotEmpty()) add(current)
}
