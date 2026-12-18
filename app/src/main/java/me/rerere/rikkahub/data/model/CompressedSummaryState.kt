package me.rerere.rikkahub.data.model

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

    fun isStale(entry: SummaryEntry): Boolean =
        entry.id.startsWith(Section.RECENT_EVENTS.prefix) && compressionEpoch - entry.updatedEpoch >= 2

    fun renderForPrompt(): String = buildString {
        append("[前情摘要]")
        for (section in Section.entries) {
            append("\n\n### ").append(section.heading)
            for (entry in entries(section)) {
                val date = entry.eventDate?.trim()?.takeIf { it.isNotEmpty() }
                val topic = stripLeadingEventDate(entry.topic.trim(), date)
                val content = stripLeadingEventDate(entry.content, date)
                append("\n- ")
                if (date != null && !topicMatchesEventDate(topic, date)) {
                    append(date).append(' ')
                }
                append(topic).append("：").append(content)
            }
        }
    }

    fun renderForPatch(): String = buildJsonObject {
        put("compressionEpoch", compressionEpoch)
        for (section in Section.entries) {
            put(section.name, buildJsonArray {
                for (entry in entries(section)) {
                    add(buildJsonObject {
                        put("id", entry.id)
                        put("topic", entry.topic)
                        put("content", entry.content)
                        entry.eventDate?.let { put("eventDate", it) }
                        put("age", compressionEpoch - entry.updatedEpoch)
                        if (isStale(entry)) put("status", "[stale_candidate]")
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
data class EntryUpdate(val id: String, val topic: String? = null, val content: String)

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

internal fun stripLeadingEventDate(text: String, eventDate: String?): String {
    val date = eventDate?.trim()?.takeIf { it.isNotEmpty() } ?: return text
    val candidates = eventDatePrefixCandidates(date)
    var current = text
    while (true) {
        val next = stripOneLeadingEventDate(current.trimStart(), candidates)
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

private fun stripOneLeadingEventDate(text: String, candidates: List<String>): String? {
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
            if (remainder.isNotEmpty() && (remainder[0].isWhitespace() || remainder[0] in EVENT_DATE_PREFIX_SEPARATORS)) {
                return remainder.trimStart { it.isWhitespace() || it in EVENT_DATE_PREFIX_SEPARATORS }
            }
        }
    }
    return null
}
