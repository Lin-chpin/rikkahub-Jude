package me.rerere.rikkahub.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.rikkahub.data.model.CompressedSummaryState
import me.rerere.rikkahub.data.model.EntryAdd
import me.rerere.rikkahub.data.model.Section
import me.rerere.rikkahub.data.model.SummaryEntry
import me.rerere.rikkahub.data.model.SummaryPatch
import me.rerere.rikkahub.data.model.parseEventLocalDate
import me.rerere.rikkahub.data.model.stripLeadingEventDate

internal fun summaryToday(): LocalDate =
    kotlin.time.Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date

internal data class SummaryReduction(
    val state: CompressedSummaryState,
    val removedCount: Int,
    val mergedCount: Int,
    val deletedIds: Set<String> = emptySet(),
)

internal object SummaryStateReducer {
    fun bootstrap(adds: List<EntryAdd>, today: LocalDate = summaryToday()): CompressedSummaryState {
        require(adds.isNotEmpty()) { "Bootstrap requires at least one entry" }
        return reduce(
            CompressedSummaryState(), SummaryPatch(adds = adds), epoch = 0, requireStaleDecisions = false, today = today,
        ).state
    }

    fun apply(
        state: CompressedSummaryState,
        patch: SummaryPatch,
        allowAdds: Boolean = true,
        requireStaleDecisions: Boolean = !allowAdds,
        advanceEpoch: Boolean = true,
        today: LocalDate = summaryToday(),
    ): SummaryReduction {
        require(state.isValid() && (!advanceEpoch || state.compressionEpoch < Int.MAX_VALUE)) { "Invalid summary state" }
        require(allowAdds || patch.adds.isEmpty()) { "Audit does not allow adds" }
        val nextEpoch = if (advanceEpoch) state.compressionEpoch + 1 else state.compressionEpoch
        return reduce(state, patch, nextEpoch, requireStaleDecisions, today)
    }

    private fun reduce(
        state: CompressedSummaryState,
        patch: SummaryPatch,
        epoch: Int,
        requireStaleDecisions: Boolean,
        today: LocalDate,
    ): SummaryReduction {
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
            if (sources.isEmpty() || sources.any { find(it) == null }) continue
            val target = sections.getValue(merge.targetSection)
            val existing = merge.targetId?.let { find(it) }
            if (merge.targetId != null && (existing == null || merge.targetId !in target)) continue
            val mergedEventDate = if (merge.targetSection == Section.RECENT_EVENTS) {
                latestEventDate((listOfNotNull(existing) + sources.mapNotNull(::find)).distinctBy { it.id }, today)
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
            val topic = (update.topic ?: entry.topic).trim()
            val content = update.content
            require(topic.isNotBlank() && content.isNotBlank()) { "Empty update topic or content" }
            sections.getValue(original.getValue(entry.id))[entry.id] =
                entry.copy(topic = topic, content = content, updatedEpoch = epoch)
        }
        // Merge sources are already gone. Only count deletions that actually remove an entry.
        val deletedIds = mutableSetOf<String>()
        for (delete in patch.deletes) {
            val entry = find(delete.id) ?: continue
            require(delete.reason.isNotBlank()) { "Delete requires a reason" }
            sections.getValue(original.getValue(entry.id)).remove(entry.id)
            deletedIds += entry.id
        }
        // A merge or update replaces the original instance even if the epoch did not advance.
        if (requireStaleDecisions) {
            val untreated = state.recentEvents.filter { state.isStale(it, today) && find(it.id) === it }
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
        val result = state.copy(
            compressionEpoch = epoch,
            stableFacts = sections.getValue(Section.STABLE_FACTS).values.toList(),
            recentEvents = events.values.toList(),
            openTodos = sections.getValue(Section.OPEN_TODOS).values.toList(),
            highWaterMarks = marks,
        )
        require(result.isValid()) { "Conflicting topics within a section, merge the affected entries" }
        return SummaryReduction(result, original.keys.count { find(it) == null }, mergedCount, deletedIds)
    }

    private fun cleanEntries(entries: Collection<SummaryEntry>, today: LocalDate): List<SummaryEntry> {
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
    private fun normalizedEventDate(date: String?, today: LocalDate): String? =
        parseEventLocalDate(date, today)?.toString() ?: date

    private fun latestDate(previous: String?, incoming: String?, today: LocalDate): String? {
        val dates = listOfNotNull(previous, incoming)
        return dates.mapNotNull { parseEventLocalDate(it, today) }.maxOrNull()?.toString() ?: incoming ?: previous
    }

    private fun latestEventDate(candidates: List<SummaryEntry>, today: LocalDate): String? {
        val dated = candidates.filter { !it.eventDate.isNullOrBlank() }
        return dated.mapNotNull { parseEventLocalDate(it.eventDate, today) }.maxOrNull()?.toString()
            ?: dated.maxWithOrNull(compareBy<SummaryEntry> { it.updatedEpoch }.thenBy { it.eventDate!! })?.eventDate
    }
}
