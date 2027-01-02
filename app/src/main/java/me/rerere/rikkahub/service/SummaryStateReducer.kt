package me.rerere.rikkahub.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.rikkahub.data.model.CompressionTimeMode
import me.rerere.rikkahub.data.model.CompressedSummaryState
import me.rerere.rikkahub.data.model.EntryAdd
import me.rerere.rikkahub.data.model.Section
import me.rerere.rikkahub.data.model.SummaryEntry
import me.rerere.rikkahub.data.model.SummaryPatch
import me.rerere.rikkahub.data.model.isExpiredSummaryEvent
import me.rerere.rikkahub.data.model.parseEventLocalDate
import me.rerere.rikkahub.data.model.stripLeadingEventDate

internal fun summaryToday(): LocalDate =
    kotlin.time.Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date

internal data class SummaryReduction(
    val state: CompressedSummaryState,
    val removedCount: Int,
    val mergedCount: Int,
    val deletedIds: Set<String> = emptySet(),
    val expiredEntries: List<SummaryEntry> = emptyList(),
)

internal object SummaryStateReducer {
    fun bootstrap(
        adds: List<EntryAdd>, today: LocalDate? = summaryToday(),
        timeMode: CompressionTimeMode = CompressionTimeMode.REAL_TIME,
    ): CompressedSummaryState {
        require(adds.isNotEmpty()) { "Bootstrap requires at least one entry" }
        return reduce(
            CompressedSummaryState(), SummaryPatch(adds = adds), epoch = 0, requireStaleDecisions = false,
            today = today.takeIf { timeMode == CompressionTimeMode.REAL_TIME }, timeMode = timeMode,
            expireDatedEvents = false,
        ).state
    }

    fun apply(
        state: CompressedSummaryState,
        patch: SummaryPatch,
        allowAdds: Boolean = true,
        requireStaleDecisions: Boolean = !allowAdds,
        advanceEpoch: Boolean = true,
        today: LocalDate? = summaryToday(),
        timeMode: CompressionTimeMode = CompressionTimeMode.REAL_TIME,
    ): SummaryReduction {
        require(state.isValid() && (!advanceEpoch || state.compressionEpoch < Int.MAX_VALUE)) { "Invalid summary state" }
        require(allowAdds || patch.adds.isEmpty()) { "Audit does not allow adds" }
        val nextEpoch = if (advanceEpoch) state.compressionEpoch + 1 else state.compressionEpoch
        return reduce(state, patch, nextEpoch, requireStaleDecisions,
            today.takeIf { timeMode == CompressionTimeMode.REAL_TIME }, timeMode, expireDatedEvents = true)
    }

    private fun reduce(
        state: CompressedSummaryState,
        patch: SummaryPatch,
        epoch: Int,
        requireStaleDecisions: Boolean,
        today: LocalDate?,
        timeMode: CompressionTimeMode,
        expireDatedEvents: Boolean,
    ): SummaryReduction {
        // Story history survives every round. Complete todos through merges that retain their outcome.
        require(timeMode != CompressionTimeMode.STORY_TIME || patch.deletes.isEmpty()) {
            "Story entries cannot be deleted; preserve events and complete todos through merges"
        }
        val sections = Section.entries.associateWith { state.entries(it).associateByTo(linkedMapOf()) { it.id } }
        val marks = Section.entries.associateWithTo(mutableMapOf()) { section ->
            maxOf(state.highWaterMarks[section] ?: 0L, sections.getValue(section).keys.maxOfOrNull {
                it.drop(1).toLong()
            } ?: 0L)
        }
        // References are scoped to the snapshot sent to the model, never to IDs allocated by this patch.
        val original = buildMap {
            sections.forEach { (section, entries) -> entries.keys.forEach { put(it, section) } }
        }
        fun find(id: String): SummaryEntry? = original[id]?.let { sections.getValue(it)[id] }
        fun allocate(section: Section): String {
            val last = marks.getValue(section)
            require(last < Long.MAX_VALUE) { "Summary ID space exhausted" }
            marks[section] = last + 1
            return section.prefix + (last + 1)
        }

        var mergedCount = 0
        for (merge in patch.merges) {
            val sources = merge.sourceIds.toSet()
            val target = sections.getValue(merge.targetSection)
            val existing = merge.targetId?.let { id ->
                requireNotNull(find(id)?.takeIf { id in target }) {
                    "Merge targetId must identify an existing entry in targetSection"
                }
            }
            if (sources.isEmpty() || sources.any { find(it) == null }) continue
            val candidates = (listOfNotNull(existing) + sources.mapNotNull(::find)).distinctBy { it.id }
            if (timeMode == CompressionTimeMode.STORY_TIME) {
                val dates = candidates.mapNotNull { it.eventDate?.takeIf(String::isNotBlank) }.distinct()
                // Different time anchors identify separate events. Keep dated events in the event section.
                require(dates.size <= 1 && (dates.isEmpty() || merge.targetSection == Section.RECENT_EVENTS)) {
                    "Keep story events with different dates in separate entries and retain dated events in RECENT_EVENTS"
                }
            }
            val mergedEventDate = if (merge.targetSection == Section.RECENT_EVENTS) {
                latestEventDate(candidates, today)
            } else {
                null
            }
            val topic = merge.topic.trim()
            val content = merge.content
            require(topic.isNotBlank() && content.isNotBlank()) { "Empty merge topic or content" }
            for (id in sources) {
                if (id != merge.targetId) sections.getValue(original.getValue(id)).remove(id)
            }
            val id = existing?.id ?: allocate(merge.targetSection)
            target[id] = SummaryEntry(
                id, topic, content, existing?.createdEpoch ?: epoch, epoch, mergedEventDate,
            )
            mergedCount++
        }
        for (update in patch.updates) {
            val entry = find(update.id) ?: continue
            val section = original.getValue(entry.id)
            val nextDate = if (section == Section.RECENT_EVENTS) {
                val rawDate = update.eventDate?.trim()?.takeIf { it.isNotEmpty() }
                if (rawDate != null) normalizedEventDate(rawDate, today) else entry.eventDate
            } else {
                entry.eventDate
            }
            val topic = stripLeadingEventDate((update.topic ?: entry.topic).trim(), nextDate).trim()
            val content = cleanContent(update.content, topic, nextDate)
            require(topic.isNotBlank() && content.isNotBlank()) { "Empty update topic or content" }
            sections.getValue(section)[entry.id] =
                entry.copy(topic = topic, content = content, updatedEpoch = epoch, eventDate = nextDate)
        }
        // Merge sources are already gone. Only count deletions that actually remove an entry.
        val deletedIds = mutableSetOf<String>()
        val expiredEntries = mutableListOf<SummaryEntry>()
        for (delete in patch.deletes) {
            val entry = find(delete.id) ?: continue
            require(delete.reason.isNotBlank()) { "Delete requires a reason" }
            if (today != null && original[entry.id] == Section.RECENT_EVENTS &&
                parseEventLocalDate(entry.eventDate, today)?.isExpiredSummaryEvent(today) == true
            ) expiredEntries += entry
            sections.getValue(original.getValue(entry.id)).remove(entry.id)
            deletedIds += entry.id
        }
        // A merge or update replaces the original instance even if the epoch did not advance.
        if (requireStaleDecisions) {
            val untreated = state.recentEvents.filter { entry ->
                // Dated events have a deterministic outcome even when the patch omits them.
                (today == null || parseEventLocalDate(entry.eventDate, today) == null) &&
                    state.isStale(entry, today, timeMode) && find(entry.id) === entry
            }
            require(untreated.isEmpty()) { "Explicitly update, merge or delete stale entries: ${untreated.map { it.id }}" }
        }
        // Normalize before matching additions so a legacy prefix cannot hide a duplicate.
        val events = sections.getValue(Section.RECENT_EVENTS)
        for (section in sections.values) {
            cleanEntries(section.values, today).forEach { section[it.id] = it }
        }
        for (addition in patch.adds) {
            val section = sections.getValue(addition.section)
            val rawDate = addition.eventDate?.trim()?.takeIf { addition.section == Section.RECENT_EVENTS && it.isNotBlank() }
            val date = normalizedEventDate(rawDate, today)
            val topic = stripLeadingEventDate(addition.topic.trim(), date).trim()
            val content = cleanContent(addition.content, topic, date)
            require(topic.isNotEmpty() && content.isNotBlank()) { "Empty add topic or content" }
            val existing = section.values.firstOrNull { it.topic.trim() == topic }
            require(timeMode != CompressionTimeMode.STORY_TIME || existing == null ||
                (existing.content == content && existing.eventDate == date)) {
                "A story addition shares an existing topic but is not identical. Use a distinct topic for a distinct event, or an explicit update"
            }
            if (existing == null) {
                val id = allocate(addition.section)
                section[id] = SummaryEntry(id, topic, content, epoch, epoch, date)
            } else {
                // A duplicate add cannot silently supersede the original text.
                val combinedContent = if (content == existing.content) existing.content else {
                    existing.content + "\n" + content
                }
                section[existing.id] = existing.copy(
                    content = combinedContent, updatedEpoch = epoch, eventDate = latestDate(existing.eventDate, date, today),
                )
                mergedCount++
            }
        }
        val recentEvents = if (today == null) events.values.toList() else {
            // Apply expiry after the model has had a chance to promote or update the event.
            val dated = events.values.map { it to parseEventLocalDate(it.eventDate, today) }
            if (expireDatedEvents) {
                dated.forEach { (entry, date) ->
                    if (date?.isExpiredSummaryEvent(today) == true) {
                        events.remove(entry.id)
                        deletedIds += entry.id
                        expiredEntries += entry
                    }
                }
            }
            dated.asSequence().filter { (entry, _) -> entry.id in events }
                .sortedWith(compareBy<Pair<SummaryEntry, LocalDate?>> { it.second == null }
                    .thenBy { it.second }.thenBy { it.first.id.drop(1).toLong() })
                .map { it.first }.toList()
        }
        val result = state.copy(
            compressionEpoch = epoch,
            stableFacts = sections.getValue(Section.STABLE_FACTS).values.toList(),
            recentEvents = recentEvents,
            openTodos = sections.getValue(Section.OPEN_TODOS).values.toList(),
            highWaterMarks = marks,
        )
        require(result.isValid()) { "Conflicting topics within a section, merge the affected entries" }
        val removedCount = original.keys.count { find(it) == null } + deletedIds.count { it !in original }
        return SummaryReduction(result, removedCount, mergedCount, deletedIds, expiredEntries)
    }

    private fun cleanEntries(entries: Collection<SummaryEntry>, today: LocalDate?): List<SummaryEntry> {
        val topics = entries.mapTo(mutableSetOf()) { it.topic.trim() }
        return entries.map { entry ->
            val date = normalizedEventDate(entry.eventDate, today)
            val clean = stripLeadingEventDate(entry.topic.trim(), date).trim()
            val topic = if (clean != entry.topic.trim() && topics.add(clean)) {
                topics.remove(entry.topic.trim())
                clean
            } else entry.topic
            entry.copy(topic = topic, content = cleanContent(entry.content, clean, date), eventDate = date)
        }
    }

    private fun cleanContent(content: String, topic: String, date: String?): String {
        var text = stripLeadingEventDate(content, date)
        while (topic.isNotEmpty()) {
            val trimmed = text.trimStart()
            if (!trimmed.startsWith(topic)) break
            val tail = trimmed.substring(topic.length).trimStart()
            if (!tail.startsWith(':') && !tail.startsWith('：')) break
            val rest = tail.substring(1).trimStart()
            if (rest.isBlank()) break
            text = stripLeadingEventDate(rest, date)
        }
        return text
    }

    // Pin legacy month/day values at write time so later reads cannot shift the event by a year.
    private fun normalizedEventDate(date: String?, today: LocalDate?): String? =
        today?.let { parseEventLocalDate(date, it)?.toString() } ?: date

    private fun latestDate(previous: String?, incoming: String?, today: LocalDate?): String? {
        val dates = listOfNotNull(previous, incoming)
        if (today == null) return incoming ?: previous
        return dates.mapNotNull { parseEventLocalDate(it, today) }.maxOrNull()?.toString() ?: incoming ?: previous
    }

    private fun latestEventDate(candidates: List<SummaryEntry>, today: LocalDate?): String? {
        val dated = candidates.filter { !it.eventDate.isNullOrBlank() }
        if (today == null) return dated.map { it.eventDate }.distinct().joinToString(" / ").takeIf { it.isNotEmpty() }
        return dated.mapNotNull { parseEventLocalDate(it.eventDate, today) }.maxOrNull()?.toString()
            ?: dated.maxWithOrNull(compareBy<SummaryEntry> { it.updatedEpoch }.thenBy { it.eventDate!! })?.eventDate
    }
}
