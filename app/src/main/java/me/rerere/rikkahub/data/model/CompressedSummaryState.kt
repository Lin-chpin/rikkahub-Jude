package me.rerere.rikkahub.data.model

import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
enum class Section(val prefix: String, val heading: String) {
    STABLE_FACTS("F", "稳定事实"),
    RECENT_EVENTS("E", "近期发展"),
    OPEN_TODOS("T", "当前待办"),
}

@Serializable
data class SummaryEntry(
    val id: String,
    val topic: String,
    val content: String,
    val createdEpoch: Int,
    val updatedEpoch: Int,
    val eventDate: String? = null,
)

@Serializable
data class CompressedSummaryState(
    val schemaVersion: Int = 1,
    val compressionEpoch: Int = 0,
    val stableFacts: List<SummaryEntry> = emptyList(),
    val recentEvents: List<SummaryEntry> = emptyList(),
    val openTodos: List<SummaryEntry> = emptyList(),
    // Keep the last allocated number even after the entire section has been deleted.
    val highWaterMarks: Map<Section, Long> = emptyMap(),
) {
    fun entries(section: Section): List<SummaryEntry> = when (section) {
        Section.STABLE_FACTS -> stableFacts
        Section.RECENT_EVENTS -> recentEvents
        Section.OPEN_TODOS -> openTodos
    }

    fun isValid(): Boolean {
        if (schemaVersion != 1 || compressionEpoch < 0 || highWaterMarks.values.any { it < 0 }) return false
        return Section.entries.all { section ->
            val ids = mutableSetOf<String>()
            val topics = mutableSetOf<String>()
            entries(section).all validEntry@{ entry ->
                val number = entry.id.drop(1).toLongOrNull() ?: return@validEntry false
                number > 0 && entry.id == section.prefix + number && ids.add(entry.id) &&
                    entry.topic.isNotBlank() && topics.add(entry.topic.trim()) && entry.content.isNotBlank() &&
                    entry.createdEpoch in 0..entry.updatedEpoch && entry.updatedEpoch <= compressionEpoch &&
                    (entry.eventDate == null || section == Section.RECENT_EVENTS && entry.eventDate.isNotBlank())
            }
        }
    }

    fun isStale(
        entry: SummaryEntry, today: LocalDate? = null,
        timeMode: CompressionTimeMode = CompressionTimeMode.REAL_TIME,
    ): Boolean {
        if (timeMode == CompressionTimeMode.STORY_TIME) return false
        if (!entry.id.startsWith(Section.RECENT_EVENTS.prefix)) return false
        val date = today?.let { parseEventLocalDate(entry.eventDate, it) }
        return if (date != null && today != null) date.isExpiredSummaryEvent(today)
        else compressionEpoch - entry.updatedEpoch >= 2
    }

    fun renderForPrompt(): String = renderPrompt(legacy = false, recognizeRanges = true)

    // Exact pre-upgrade projection distinguishes an old saved summary from a manual edit.
    internal fun renderForPromptLegacyRaw(): String = renderPrompt(legacy = true, recognizeRanges = false)

    internal fun renderForPromptBeforeRanges(): String = renderPrompt(legacy = false, recognizeRanges = false)

    // Use the stored order so older state still compares exactly to its saved summary.
    private fun renderPrompt(legacy: Boolean, recognizeRanges: Boolean): String = buildString {
        append("[前情摘要]")
        for (section in Section.entries) {
            append("\n\n### ").append(section.heading)
            for (entry in entries(section)) {
                val date = entry.eventDate?.trim()?.takeIf { it.isNotEmpty() }
                val topic = stripLeadingEventDate(entry.topic.trim(), date, legacy, recognizeRanges)
                val content = stripLeadingEventDate(entry.content, date, legacy, recognizeRanges)
                append("\n- ")
                if (date != null && !topicMatchesEventDate(topic, date) &&
                    !(recognizeRanges && startsWithEventRange(topic, date))
                ) {
                    append(date).append(' ')
                }
                append(topic).append("：").append(content)
            }
        }
    }

    fun renderForPatch(
        today: LocalDate? = null, timeMode: CompressionTimeMode = CompressionTimeMode.REAL_TIME,
    ): String = buildJsonObject {
        if (timeMode == CompressionTimeMode.REAL_TIME) put("compressionEpoch", compressionEpoch)
        for (section in Section.entries) {
            put(section.name, buildJsonArray {
                for (entry in entries(section)) {
                    add(buildJsonObject {
                        put("id", entry.id)
                        put("topic", entry.topic)
                        put("content", entry.content)
                        entry.eventDate?.let { put("eventDate", it) }
                        if (timeMode == CompressionTimeMode.REAL_TIME) put("age", compressionEpoch - entry.updatedEpoch)
                        if (timeMode == CompressionTimeMode.REAL_TIME && section == Section.RECENT_EVENTS && today != null) {
                            parseEventLocalDate(entry.eventDate, today)?.let { put("daysAgo", it.daysUntil(today)) }
                        }
                        if (isStale(entry, today, timeMode)) put("status", "[stale_candidate]")
                    })
                }
            })
        }
    }.toString()
}

@Serializable
data class SummaryPatch(
    val updates: List<EntryUpdate> = emptyList(),
    val merges: List<EntryMerge> = emptyList(),
    val deletes: List<EntryDelete> = emptyList(),
    val adds: List<EntryAdd> = emptyList(),
)

@Serializable
data class EntryUpdate(
    val id: String,
    val topic: String? = null,
    val content: String,
    val eventDate: String? = null,
)

@Serializable
data class EntryMerge(
    val sourceIds: List<String>,
    val targetSection: Section,
    val targetId: String? = null,
    val topic: String,
    val content: String,
)

@Serializable
data class EntryDelete(val id: String, val reason: String)

@Serializable
data class EntryAdd(
    val section: Section,
    val topic: String,
    val content: String,
    val eventDate: String? = null,
)

private val ISO_EVENT_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")
private val SHORT_EVENT_DATE_REGEX = Regex("""^\d{2}-\d{2}$""")
private val EVENT_DATE_PREFIX_SEPARATORS = setOf(':', '：', '-', '–', '—', '·', '、', ',', '，')

internal const val STALE_EVENT_AGE_DAYS = 7
private val EVENT_DATE_SUFFIXES = setOf('点', '时', '分', '秒', '日', '号', '年', '月', '至', '到', '~', '～')

internal fun LocalDate.isExpiredSummaryEvent(today: LocalDate): Boolean =
    daysUntil(today) >= STALE_EVENT_AGE_DAYS

internal fun parseEventLocalDate(eventDate: String?, today: LocalDate): LocalDate? {
    val date = eventDate?.trim() ?: return null
    return try {
        when {
            ISO_EVENT_DATE_REGEX.matches(date) -> LocalDate.parse(date)
            SHORT_EVENT_DATE_REGEX.matches(date) -> {
                val month = date.take(2).toInt()
                val day = date.takeLast(2).toInt()
                val currentMonth = today.month.ordinal + 1
                val future = month > currentMonth || (month == currentMonth && day > today.day)
                LocalDate(if (future) today.year - 1 else today.year, month, day)
            }
            else -> null
        }
    } catch (_: IllegalArgumentException) {
        null
    }
}

private val EVENT_RANGE = Regex("""^((?:\d{4}-)?\d{2}-\d{2})\s*[至到~～–—-]\s*((?:\d{4}-)?(?:\d{2}-)?\d{1,2})(?!\d)""")

private fun startsWithEventRange(topic: String, eventDate: String): Boolean {
    val (start, end) = EVENT_RANGE.find(topic)?.destructured ?: return false
    if (!ISO_EVENT_DATE_REGEX.matches(eventDate) && !SHORT_EVENT_DATE_REGEX.matches(eventDate)) return false
    val from = start.takeLast(5)
    val to = if (end.length <= 2) from.take(3) + end.padStart(2, '0') else end.takeLast(5)
    val day = eventDate.takeLast(5)
    // An undated December–January span may start in the year before the event.
    val wraps = from > to
    val startYear = start.takeIf { it.length == 10 }?.take(4)?.toInt()
    val endYear = end.takeIf { it.length == 10 }?.take(4)?.toInt()
    val eventYear = eventDate.takeIf { it.length == 10 }?.take(4)?.toInt()
    val firstYear = startYear ?: endYear?.minus(if (wraps) 1 else 0)
        ?: ((eventYear ?: 2000) - if (wraps && day <= to) 1 else 0)
    val lastYear = endYear ?: firstYear + if (wraps) 1 else 0
    val year = eventYear ?: firstYear + if (day < from) 1 else 0
    fun atYear(value: String, y: Int): LocalDate? = try {
        LocalDate(y, value.take(2).toInt(), value.takeLast(2).toInt())
    } catch (_: IllegalArgumentException) {
        null
    }
    val date = atYear(day, year) ?: return false
    val lower = atYear(from, firstYear) ?: return false
    val upper = atYear(to, lastYear) ?: return false
    return date in lower..upper
}

internal fun stripLeadingEventDate(
    text: String,
    eventDate: String?,
    legacy: Boolean = false,
    recognizeRanges: Boolean = true,
): String {
    val date = eventDate?.trim()?.takeIf { it.isNotEmpty() } ?: return text
    val candidates = eventDatePrefixCandidates(date)
    var current = text
    while (true) {
        if (recognizeRanges && startsWithEventRange(current.trimStart(), date)) return current
        val next = stripOneLeadingEventDate(current.trimStart(), candidates, legacy)
        if (next == null || next.isBlank()) return current
        current = next
    }
}

private fun topicMatchesEventDate(topic: String, eventDate: String): Boolean {
    val trimmed = topic.trim()
    val unwrapped = when {
        trimmed.startsWith('[') && trimmed.endsWith(']') -> trimmed.substring(1, trimmed.length - 1).trim()
        trimmed.startsWith('(') && trimmed.endsWith(')') -> trimmed.substring(1, trimmed.length - 1).trim()
        trimmed.startsWith('（') && trimmed.endsWith('）') -> trimmed.substring(1, trimmed.length - 1).trim()
        else -> trimmed
    }
    return eventDatePrefixCandidates(eventDate).any { candidate ->
        unwrapped == candidate ||
            (SHORT_EVENT_DATE_REGEX.matches(candidate) && ISO_EVENT_DATE_REGEX.matches(unwrapped) && unwrapped.endsWith("-$candidate"))
    }
}

private fun eventDatePrefixCandidates(eventDate: String): List<String> = buildList {
    add(eventDate)
    if (ISO_EVENT_DATE_REGEX.matches(eventDate)) {
        add(eventDate.substring(5))
    }
}

private fun stripOneLeadingEventDate(text: String, candidates: List<String>, legacy: Boolean): String? {
    val expanded = buildList {
        addAll(candidates)
        for (candidate in candidates) {
            if (SHORT_EVENT_DATE_REGEX.matches(candidate) && text.length >= 5 + candidate.length) {
                val bare = text.substring(0, 5 + candidate.length)
                if (ISO_EVENT_DATE_REGEX.matches(bare) && bare.endsWith("-$candidate")) {
                    add(0, bare)
                } else if (text.length >= 6 + candidate.length && text[0] in setOf('[', '(', '（')) {
                    val inner = text.substring(1, 6 + candidate.length)
                    if (ISO_EVENT_DATE_REGEX.matches(inner) && inner.endsWith("-$candidate")) {
                        add(0, inner)
                    }
                }
            }
        }
    }.distinct()
    for (candidate in expanded) {
        for (wrapped in listOf("[$candidate]", "($candidate)", "（$candidate）")) {
            if (text.startsWith(wrapped)) {
                val remainder = text.substring(wrapped.length)
                return remainder.trimStart { it.isWhitespace() || it in EVENT_DATE_PREFIX_SEPARATORS }
            }
        }
        if (text.startsWith(candidate)) {
            val remainder = text.substring(candidate.length)
            val next = remainder.firstOrNull() ?: continue
            val datePrefix = ISO_EVENT_DATE_REGEX.matches(candidate) || SHORT_EVENT_DATE_REGEX.matches(candidate)
            if (next.isWhitespace() || next in EVENT_DATE_PREFIX_SEPARATORS ||
                (!legacy && datePrefix && !next.isDigit() && next !in EVENT_DATE_SUFFIXES)
            ) {
                return remainder.trimStart { it.isWhitespace() || it in EVENT_DATE_PREFIX_SEPARATORS }
            }
        }
    }
    return null
}
