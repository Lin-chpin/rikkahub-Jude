package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.handleMessageChunk
import kotlin.uuid.Uuid

internal class StreamRepetitionGuard {
    private var messageId: Uuid? = null
    private var body = StreamBody()

    fun append(id: Uuid, text: CharSequence): Boolean = bodyFor(id).append(text) != null

    fun applyChunk(
        messages: List<UIMessage>,
        chunk: MessageChunk,
        model: Model? = null,
    ): StreamUpdate {
        val choice = chunk.choices.firstOrNull()
        val incoming = choice?.delta ?: choice?.message
        if (incoming?.role != MessageRole.ASSISTANT) {
            return StreamUpdate(messages.handleMessageChunk(chunk, model))
        }

        val previous = messages.last()
        if (previous.role != MessageRole.ASSISTANT || messageId != previous.id) {
            body = StreamBody()
            if (previous.role == MessageRole.ASSISTANT) {
                previous.parts.forEach { part ->
                    if (part is UIMessagePart.Text) body.seed(part.text)
                }
            }
        }

        val checked = inspectChunk(chunk)
        val assembled = messages.handleMessageChunk(checked.chunk, model)
        val updated = checked.cutoff?.let { cutoff ->
            val last = assembled.last()
            assembled.dropLast(1) + last.copy(parts = last.parts.retainTextPrefix(cutoff))
        } ?: assembled
        // The first assistant delta can create a new message after a user turn.
        messageId = updated.last().id
        return StreamUpdate(updated, checked.cutoff != null)
    }

    private fun inspectChunk(chunk: MessageChunk): CheckedStreamChunk {
        val choice = chunk.choices.first()
        val message = requireNotNull(choice.delta ?: choice.message)
        for ((index, part) in message.parts.withIndex()) {
            if (part !is UIMessagePart.Text) continue
            val precedingCharacters = body.characters
            val remaining = body.remainingCharacters
            val scanned = part.text.prefixWithoutBrokenSurrogate(minOf(part.text.length, remaining))
            val cutoff = body.append(scanned)
                ?: if (scanned.length < part.text.length) body.characters else null
            if (cutoff != null) {
                val prefix = scanned.prefixWithoutBrokenSurrogate((cutoff - precedingCharacters).coerceAtLeast(0))
                val accepted = message.parts.take(index) + listOfNotNull(prefix.takeIf { it.isNotEmpty() }?.let {
                    part.withTextPrefix(it)
                }) + message.parts.drop(index + 1).filterIsInstance<UIMessagePart.Tool>()
                val limited = message.copy(parts = accepted)
                val limitedChoice = if (choice.delta != null) {
                    choice.copy(delta = limited)
                } else {
                    choice.copy(message = limited)
                }
                return CheckedStreamChunk(
                    chunk.copy(choices = listOf(limitedChoice) + chunk.choices.drop(1)),
                    cutoff = cutoff,
                )
            }
        }
        return CheckedStreamChunk(chunk)
    }

    private fun bodyFor(id: Uuid): StreamBody {
        if (id != messageId) {
            messageId = id
            body = StreamBody()
        }
        return body
    }

    internal data class StreamUpdate(val messages: List<UIMessage>, val stopped: Boolean = false)

    private data class CheckedStreamChunk(val chunk: MessageChunk, val cutoff: Int? = null)

    private class StreamBody {
        private var totalCharacters = 0
        private var nextTemplateCheck = TEMPLATE_MIN_CHARACTERS
        private val proseTail = StringBuilder()
        private val line = StringBuilder()
        private val paragraphSkeleton = StringBuilder()
        private val paragraphWindow = ArrayDeque<Paragraph>()
        private var lineStart = 0
        private var paragraphStart = 0
        private var fence: Fence? = null
        private var timestampRun: TimestampRun? = null
        private var timestampCutoff: Int? = null

        val characters: Int get() = totalCharacters
        val remainingCharacters: Int get() = MAX_CHARACTERS - characters

        fun seed(text: String) {
            val length = minOf(text.length, remainingCharacters)
            consume(text, 0, length)
        }

        fun append(text: CharSequence): Int? {
            if (text.length > remainingCharacters) return totalCharacters
            var start = 0
            while (start < text.length) {
                val end = minOf(start + EXACT_CHECK_INTERVAL, text.length)
                consume(text, start, end)
                repeatedTailCutoff(end - start)?.let { return it }
                timestampCutoff?.let { return it }
                if (totalCharacters >= nextTemplateCheck) {
                    nextTemplateCheck = totalCharacters + TEMPLATE_CHECK_INTERVAL
                    repeatedTemplateCutoff()?.let { return it }
                }
                start = end
            }
            return null
        }

        private fun consume(text: CharSequence, from: Int, end: Int) {
            var start = from
            while (start < end) {
                var newline = start
                while (newline < end && text[newline] != '\n') newline++
                line.append(text, start, newline)
                totalCharacters += newline - start
                if (newline == end) {
                    break
                }
                totalCharacters++
                finishLine()
                lineStart = totalCharacters
                start = newline + 1
            }
        }

        private fun finishLine() {
            val delimiter = line.fenceDelimiter()
            val openFence = fence
            when {
                openFence != null -> {
                    if (delimiter != null && delimiter.marker == openFence.marker &&
                        delimiter.length >= openFence.length && line.isBlankFrom(delimiter.end)
                    ) {
                        fence = null
                    }
                }

                delimiter != null -> {
                    finishParagraph()
                    proseTail.clear()
                    timestampRun = null
                    fence = delimiter
                }

                line.isStructuredRow() -> {
                    finishParagraph()
                    proseTail.clear()
                    timestampRun = null
                }

                else -> {
                    val start = (line.length - (TAIL_CHARACTERS - 1)).coerceAtLeast(0)
                    proseTail.append(line, start, line.length).append('\n')
                    val overflow = proseTail.length - TAIL_CHARACTERS
                    if (overflow > 0) proseTail.delete(0, overflow)
                    if (line.isBlank()) {
                        finishParagraph()
                        timestampRun = null
                    } else {
                        if (paragraphSkeleton.isEmpty()) paragraphStart = lineStart
                        val before = paragraphSkeleton.length
                        line.appendSkeletonTo(paragraphSkeleton)
                        trackTimestampLine(paragraphSkeleton, before)
                    }
                }
            }
            line.clear()
        }

        private fun trackTimestampLine(skeleton: StringBuilder, start: Int) {
            if (skeleton.length - start < MIN_TIMESTAMP_PROSE_LENGTH || !timestampPattern.containsMatchIn(line)) {
                timestampRun = null
                return
            }
            val template = skeleton.substring(start)
            val previous = timestampRun
            if (previous == null || previous.template != template) {
                timestampRun = TimestampRun(template)
                return
            }
            val duplicateStart = previous.duplicateStart ?: lineStart
            val count = previous.count + 1
            timestampRun = TimestampRun(template, count, duplicateStart)
            if (count >= MIN_TEMPLATE_REPEATS && timestampCutoff == null) timestampCutoff = duplicateStart
        }

        private fun finishParagraph() {
            if (paragraphSkeleton.isEmpty()) return
            if (paragraphWindow.size == PARAGRAPH_WINDOW_SIZE) paragraphWindow.removeFirst()
            paragraphWindow.addLast(Paragraph(paragraphSkeleton.toString(), paragraphStart))
            paragraphSkeleton.clear()
        }

        private fun repeatedTailCutoff(newCharacters: Int): Int? {
            if (fence != null || line.fenceDelimiter() != null) return null
            val fromLine = minOf(line.length, TAIL_CHARACTERS)
            val fromProse = minOf(proseTail.length, TAIL_CHARACTERS - fromLine)
            if (fromLine + fromProse < MIN_REPEAT_LENGTH * MIN_EXACT_REPEATS) return null
            val tail = buildString(fromLine + fromProse) {
                append(proseTail, proseTail.length - fromProse, proseTail.length)
                append(line, line.length - fromLine, line.length)
            }
            val minimumEnd = maxOf(MIN_REPEAT_LENGTH * MIN_EXACT_REPEATS, tail.length - newCharacters + 1)
            for (end in minimumEnd..tail.length) {
                val maxLength = minOf(MAX_REPEAT_LENGTH, end / MIN_EXACT_REPEATS)
                for (length in MIN_REPEAT_LENGTH..maxLength) {
                    if (tail[end - 1] != tail[end - 1 - length]) continue
                    val last = end - length
                    val repeated = (1 until MIN_EXACT_REPEATS).all { previous ->
                        tail.regionMatches(last, tail, last - length * previous, length)
                    }
                    if (!repeated || (last until end).count { tail[it].isLetter() } < 4) continue
                    if (line.isStructuredRow()) return null
                    var start = end - length * MIN_EXACT_REPEATS
                    while (start > 0 && tail[start - 1] == tail[start - 1 + length]) start--
                    var cutoff = start + length
                    // A preceding sentence may share punctuation with the repeat detected out of phase.
                    while (cutoff < end && tail[cutoff] in SENTENCE_TERMINATORS) cutoff++
                    return totalCharacters - tail.length + cutoff
                }
            }
            return null
        }

        private fun repeatedTemplateCutoff(): Int? {
            if (paragraphWindow.size < PARAGRAPH_WINDOW_SIZE - 1) return null
            val current = buildString {
                append(paragraphSkeleton)
                if (fence == null && line.fenceDelimiter() == null && !line.isStructuredRow()) {
                    line.appendSkeletonTo(this)
                }
            }
            val currentStart = if (paragraphSkeleton.isEmpty()) lineStart else paragraphStart
            val recent = if (current.isEmpty()) paragraphWindow else paragraphWindow + Paragraph(current, currentStart)
            if (recent.size < PARAGRAPH_WINDOW_SIZE) return null
            val window = recent.takeLast(PARAGRAPH_WINDOW_SIZE)
            val counts = window.groupingBy { it.skeleton }.eachCount()
            if (counts.size * 4 >= PARAGRAPH_WINDOW_SIZE) return null
            val repeated = counts.filterValues { it >= MIN_TEMPLATE_REPEATS }.keys
            if (repeated.isEmpty()) return null
            val first = window.indexOfFirst { it.skeleton in repeated }
            return window.drop(first + 1).firstOrNull { it.skeleton == window[first].skeleton }?.start
        }
    }

    private data class Fence(val marker: Char, val length: Int, val end: Int)
    private data class Paragraph(val skeleton: String, val start: Int)
    private data class TimestampRun(val template: String, val count: Int = 1, val duplicateStart: Int? = null)

    private companion object {
        const val MAX_CHARACTERS = 64_000
        const val TEMPLATE_MIN_CHARACTERS = 4_000
        const val EXACT_CHECK_INTERVAL = 32
        const val TEMPLATE_CHECK_INTERVAL = 256
        const val MIN_REPEAT_LENGTH = 6
        const val MAX_REPEAT_LENGTH = 200
        const val MIN_EXACT_REPEATS = 4
        const val TAIL_CHARACTERS = MAX_REPEAT_LENGTH * (MIN_EXACT_REPEATS + 1) + EXACT_CHECK_INTERVAL
        const val PARAGRAPH_WINDOW_SIZE = 40
        const val MIN_TEMPLATE_REPEATS = 8
        const val MIN_TIMESTAMP_PROSE_LENGTH = 12
        const val SENTENCE_TERMINATORS = ".!?。！？…"

        fun CharSequence.fenceDelimiter(): Fence? {
            var start = 0
            while (start < length && this[start] == ' ') {
                start++
                if (start > 3) return null
            }
            val marker = getOrNull(start)?.takeIf { it == '`' || it == '~' } ?: return null
            var end = start
            while (end < length && this[end] == marker) end++
            return if (end - start >= 3) Fence(marker, end - start, end) else null
        }

        fun CharSequence.isBlankFrom(start: Int): Boolean =
            (start until length).all { this[it].isWhitespace() }

        private const val NUMBER = "[\\p{Nd}零〇一二两兩三四五六七八九十百千万萬亿億廿卅壹贰貳叁參肆伍陆陸柒捌玖拾佰仟]"
        private const val CLOCK = "${NUMBER}{1,3}[点點时時](?:半|${NUMBER}{1,3}(?:分(?:${NUMBER}{1,3}秒)?|刻)?)?"
        private val timestampPattern = Regex("""\p{Nd}{1,2}[:：]\p{Nd}{2}(?:[:：]\p{Nd}{2})?|$CLOCK""")
        // Numeric normalization would turn distinct agenda times and table cells into identical prose.
        private val agendaPrefix = Regex("""^\s*(?:[-*+•]|\d+[.)、])?\s*[\[【(（]?(?:\p{Nd}{1,2}[:：]\p{Nd}{2}|$CLOCK)""")

        fun CharSequence.isStructuredRow(): Boolean {
            val firstPipe = indexOf('|')
            return (firstPipe >= 0 && indexOf('|', firstPipe + 1) >= 0) || agendaPrefix.containsMatchIn(this)
        }

        private const val DATE = "(?:${NUMBER}{2,8}年)?${NUMBER}{1,3}月${NUMBER}{1,3}[日号號]|" +
            "${NUMBER}{2,8}年|${NUMBER}{1,3}月"
        private const val DURATION = "(?:${NUMBER}{1,12}(?:个|個)?(?:小时|小時|分钟|分鐘|秒钟|秒鐘|天|星期|周|週|个月|個月|秒)){1,4}(?:半)?"
        private val numericExpressions = Regex(
            "$DATE|$CLOCK|$DURATION|(?<=第)${NUMBER}{1,12}|${NUMBER}{1,12}(?=[位次条條件项項个個份本张張页頁章集轮輪岁歲元层層]|公里)",
        )

        fun CharSequence.appendSkeletonTo(target: StringBuilder) {
            var cursor = 0
            for (match in numericExpressions.findAll(this)) {
                appendLettersTo(target, cursor, match.range.first)
                cursor = match.range.last + 1
            }
            appendLettersTo(target, cursor, length)
        }

        fun CharSequence.appendLettersTo(target: StringBuilder, start: Int, end: Int) {
            for (index in start until end) {
                val character = this[index]
                if (character.isLetter()) target.append(character.lowercaseChar())
            }
        }

        fun String.prefixWithoutBrokenSurrogate(limit: Int): String {
            val end = if (limit in 1 until length && this[limit - 1].isHighSurrogate() && this[limit].isLowSurrogate()) {
                limit - 1
            } else {
                limit
            }
            return substring(0, end)
        }

        fun List<UIMessagePart>.retainTextPrefix(characters: Int): List<UIMessagePart> = buildList {
            var remaining = characters
            for (part in this@retainTextPrefix) {
                if (part is UIMessagePart.Text) {
                    if (part.text.length > remaining) {
                        val prefix = part.text.prefixWithoutBrokenSurrogate(remaining)
                        if (prefix.isNotEmpty()) add(part.withTextPrefix(prefix))
                        remaining = 0
                        continue
                    }
                    remaining -= part.text.length
                }
                add(part)
            }
        }

        // A provider signature cannot describe a text block shortened by the client.
        fun UIMessagePart.Text.withTextPrefix(prefix: String): UIMessagePart.Text =
            if (prefix.length == text.length) this else copy(text = prefix, metadata = metadata?.withoutThoughtSignature())

        fun JsonObject.withoutThoughtSignature(): JsonObject? =
            (this - "thoughtSignature").takeIf { it.isNotEmpty() }?.let(::JsonObject)
    }
}
