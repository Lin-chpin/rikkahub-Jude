package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.CompressedSummaryState
import me.rerere.rikkahub.data.model.EntryAdd
import me.rerere.rikkahub.data.model.Section
import me.rerere.rikkahub.data.model.SummaryEntry
import me.rerere.rikkahub.data.model.SummaryPatch
import me.rerere.rikkahub.data.model.stripLeadingEventDate

internal data class SummaryReduction(
    val state: CompressedSummaryState,
    val removedCount: Int,
    val mergedCount: Int,
)

internal object SummaryStateReducer {
    fun bootstrap(adds: List<EntryAdd>): CompressedSummaryState {
        require(adds.isNotEmpty()) { "Bootstrap requires at least one entry" }
        return reduce(CompressedSummaryState(), SummaryPatch(adds = adds), epoch = 0, requireStaleDecisions = false).state
    }

    fun apply(
        state: CompressedSummaryState,
        patch: SummaryPatch,
        allowAdds: Boolean = true,
        requireStaleDecisions: Boolean = !allowAdds,
        advanceEpoch: Boolean = true,
    ): SummaryReduction {
        require(state.isValid() && (!advanceEpoch || state.compressionEpoch < Int.MAX_VALUE)) { "Invalid summary state" }
        require(allowAdds || patch.adds.isEmpty()) { "Audit does not allow adds" }
        val nextEpoch = if (advanceEpoch) state.compressionEpoch + 1 else state.compressionEpoch
        return reduce(state, patch, nextEpoch, requireStaleDecisions)
    }

    private fun reduce(
        state: CompressedSummaryState,
        patch: SummaryPatch,
        epoch: Int,
        requireStaleDecisions: Boolean,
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
                latestEventDate((listOfNotNull(existing) + sources.mapNotNull(::find)).distinctBy { it.id })
            } else {
                null
            }
            val topic = stripLeadingEventDate(merge.topic.trim(), mergedEventDate).trim()
            val content = stripLeadingEventDate(merge.content, mergedEventDate)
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
            val topic = stripLeadingEventDate((update.topic ?: entry.topic).trim(), entry.eventDate).trim()
            val content = stripLeadingEventDate(update.content, entry.eventDate)
            require(topic.isNotBlank() && content.isNotBlank()) { "Empty update topic or content" }
            sections.getValue(original.getValue(entry.id))[entry.id] =
                entry.copy(topic = topic, content = content, updatedEpoch = epoch)
        }
        for (delete in patch.deletes) {
            val entry = find(delete.id) ?: continue
            require(delete.reason.isNotBlank()) { "Delete requires a reason" }
            sections.getValue(original.getValue(entry.id)).remove(entry.id)
        }
        for (addition in patch.adds) {
            val section = sections.getValue(addition.section)
            val date = addition.eventDate?.trim()?.takeIf { addition.section == Section.RECENT_EVENTS && it.isNotBlank() }
            val topic = stripLeadingEventDate(addition.topic.trim(), date).trim()
            val content = stripLeadingEventDate(addition.content, date)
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
                    content = combinedContent, updatedEpoch = epoch, eventDate = date ?: existing.eventDate,
                )
                mergedCount++
            }
        }
        if (requireStaleDecisions) {
            val untreated = state.recentEvents.filter { state.isStale(it) && find(it.id)?.updatedEpoch == it.updatedEpoch }
            require(untreated.isEmpty()) { "Explicitly update, merge or delete stale entries: ${untreated.map { it.id }}" }
        }
        val result = state.copy(
            compressionEpoch = epoch,
            stableFacts = sections.getValue(Section.STABLE_FACTS).values.toList(),
            recentEvents = sections.getValue(Section.RECENT_EVENTS).values.toList(),
            openTodos = sections.getValue(Section.OPEN_TODOS).values.toList(),
            highWaterMarks = marks,
        )
        require(result.isValid()) { "Conflicting topics within a section, merge the affected entries" }
        return SummaryReduction(result, original.keys.count { find(it) == null }, mergedCount)
    }

    private fun latestEventDate(candidates: List<SummaryEntry>): String? {
        val dated = candidates.filter { !it.eventDate.isNullOrBlank() }
        if (dated.isEmpty()) return null
        return if (dated.all { ISO_DATE_PATTERN.matches(it.eventDate!!) }) {
            dated.maxOf { it.eventDate!! }
        } else {
            dated.maxWith(compareBy<SummaryEntry> { it.updatedEpoch }.thenBy { it.eventDate!! }).eventDate
        }
    }
}

private val ISO_DATE_PATTERN = Regex("""^\d{4}-\d{2}-\d{2}$""")
