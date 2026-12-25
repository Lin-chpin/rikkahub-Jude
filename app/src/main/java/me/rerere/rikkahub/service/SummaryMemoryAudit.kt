package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.CompressedSummaryState
import me.rerere.rikkahub.data.model.Section
import me.rerere.rikkahub.data.model.SummaryEntry

private val memoryPointer = Regex(
    """浮现记忆|m?emergent_memory|已存(?:入)?[^，。；\n]{0,8}记忆|另存[^，。；\n]{0,20}记忆""",
    RegexOption.IGNORE_CASE,
)

private fun trigrams(text: String): Set<String> {
    val normalized = text.lowercase().filter { it.isLetterOrDigit() }
    return buildSet {
        for (i in 0 until normalized.length - 2) add(normalized.substring(i, i + 3))
    }
}

// Each hit is a refinement hint, never a reason to discard the whole line.
internal fun detectSummaryMemoryOverlaps(summary: String, targets: List<MemoryDedupeTarget>): List<String> = buildList {
    val lines = summary.lines()
    lines.forEachIndexed { index, line ->
        if (memoryPointer.containsMatchIn(line)) add("Line ${index + 1} pointer: ${line.trim()}")
    }
    if (targets.isEmpty()) return@buildList

    // Index the shorter summary once so each memory body only visits lines sharing a trigram.
    val postings = mutableMapOf<String, MutableList<Int>>()
    val sizes = IntArray(lines.size) { index ->
        val grams = trigrams(lines[index])
        for (gram in grams) postings.getOrPut(gram) { mutableListOf() }.add(index)
        grams.size
    }
    val folded = lines.map { it.lowercase() }
    val counts = IntArray(lines.size)
    for (target in targets) {
        val keywords = if (target.isEmergent) {
            target.keywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        } else emptyList()
        val body = trigrams(target.body)
        counts.fill(0)
        for (gram in body) postings[gram]?.forEach { counts[it]++ }
        for (index in lines.indices) {
            val common = counts[index]
            val repeated = common >= 6 && common * 100L >= minOf(sizes[index], body.size) * 28L
            if (!repeated) {
                if (keywords.size < 2) continue
                var matched = 0
                for (keyword in keywords) {
                    if (keyword in folded[index] && ++matched == 2) break
                }
                if (matched < 2) continue
            }
            add("Line ${index + 1} memory: ${target.title}")
        }
    }
}

private val datedFact = Regex("""(?<!\d)(?:\d{4}-)?(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\d|3[01])(?!\d)""")

private class BodyGrams(text: String) {
    private val normalized = text.lowercase().filter { it.isLetterOrDigit() }
    val pairs = normalized.windowedToSet(2)
    val triples = normalized.windowedToSet(3)
}

private fun String.windowedToSet(width: Int) = buildSet {
    for (i in 0..(this@windowedToSet.length - width)) add(this@windowedToSet.substring(i, i + width))
}

private class SharedGrams(left: Set<String>, right: Set<String>) {
    private val shorter = minOf(left.size, right.size)
    val count = if (left.size <= right.size) left.count { it in right } else right.count { it in left }

    fun reaches(minimum: Int, percent: Int) = count >= minimum && count * 100L >= shorter * percent.toLong()
}

// A shared English name should contribute one token, not a chain of matching substrings.
private val internalToken = Regex("""[a-z]+|[\p{L}\p{Nd}]""")

private fun internalGrams(text: String, width: Int): Set<String> {
    val tokens = internalToken.findAll(text.lowercase()).map { it.value }
    return tokens.windowed(width) { it.joinToString(" ") }.toSet()
}

private class AuditEntry(val section: Section, val entry: SummaryEntry) {
    val body by lazy(LazyThreadSafetyMode.NONE) { BodyGrams(entry.content) }
    val topicPairs = internalGrams(entry.topic, 2)
    private val contentPairs by lazy(LazyThreadSafetyMode.NONE) { internalGrams(entry.content, 2) }
    private val contentTriples by lazy(LazyThreadSafetyMode.NONE) { internalGrams(entry.content, 3) }
    val text = "${entry.topic} ${entry.content}".lowercase()
    val label = "Entry ${entry.id}(${entry.topic})"

    fun overlapsMemory(other: BodyGrams, keywords: List<String>): Boolean {
        val triples = SharedGrams(body.triples, other.triples)
        if (triples.reaches(6, 22) || triples.reaches(8, 14)) return true
        val pairs = SharedGrams(body.pairs, other.pairs)
        if (pairs.reaches(14, 30)) return true
        // Keywords can describe the topic of a new event without repeating the stored fact.
        return (pairs.reaches(5, 15) || triples.reaches(2, 10)) &&
            keywords.asSequence().filter { it in text }.take(2).count() == 2
    }

    fun overlapsResident(other: BodyGrams): Boolean =
        SharedGrams(body.triples, other.triples).reaches(8, 18) ||
            SharedGrams(body.pairs, other.pairs).reaches(16, 32)

    fun duplicates(other: AuditEntry): Boolean {
        if (entry.content.equals(other.entry.content, ignoreCase = true) &&
            contentPairs.isNotEmpty() && body.triples.size >= 6
        ) return true
        val triples = SharedGrams(contentTriples, other.contentTriples)
        val pairs = SharedGrams(contentPairs, other.contentPairs)
        val related = section == other.section && SharedGrams(topicPairs, other.topicPairs).count >= 2
        if (related && pairs.reaches(4, 22)) return true
        // Distinct events can share a recurring phrase while describing different outcomes.
        if (section == Section.RECENT_EVENTS && other.section == section && !related) {
            return triples.reaches(6, 40) || pairs.reaches(10, 50)
        }
        return triples.reaches(6, 22) || pairs.reaches(10, 30)
    }
}

// Topic similarity alone is a prompt hint, never a cleanup trigger or a rejection criterion.
internal fun summaryTopicReviewHints(state: CompressedSummaryState): List<String> = buildList {
    val events = state.recentEvents.map { AuditEntry(Section.RECENT_EVENTS, it) }
    for ((index, item) in events.withIndex()) {
        for (j in 0 until index) {
            val earlier = events[j]
            if (SharedGrams(earlier.topicPairs, item.topicPairs).reaches(2, 60) && !earlier.duplicates(item)) {
                add("${earlier.entry.id} and ${item.entry.id}")
            }
        }
    }
}

// Structured prompts contain IDs, not rendered line numbers. Compare content independently
// from the topic and date so shared labels alone never establish external overlap.
internal fun detectSummaryStateOverlaps(
    state: CompressedSummaryState,
    memoryTargets: List<MemoryDedupeTarget>,
    residentTargets: List<ResidentPromptTarget>,
): List<String> {
    val entries = Section.entries.flatMap { section -> state.entries(section).map { AuditEntry(section, it) } }
    if (entries.isEmpty()) return emptyList()
    val hits = linkedSetOf<String>()
    for ((index, item) in entries.withIndex()) {
        if (memoryPointer.containsMatchIn(item.text)) hits += "${item.label} memory pointer"
        if (item.section == Section.STABLE_FACTS && datedFact.containsMatchIn(item.entry.content)) {
            hits += "Dated detail in STABLE_FACTS: ${item.entry.id} — keep lasting rule only or move dated event"
        }
        for (j in 0 until index) {
            val earlier = entries[j]
            if (earlier.duplicates(item)) {
                hits += "Internal duplicate: ${earlier.entry.id} <-> ${item.entry.id} — merge into one entry"
            }
        }
    }
    for (target in memoryTargets) {
        val body = BodyGrams(target.body)
        val keywords = if (target.isEmergent) {
            target.keywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        } else emptyList()
        for (item in entries) {
            if (item.overlapsMemory(body, keywords)) hits += "${item.label} overlaps memory [${target.title}]"
        }
    }
    for (target in residentTargets) {
        val body = BodyGrams(target.body)
        for (item in entries) {
            if (item.overlapsResident(body)) hits += "${item.label} overlaps ${target.source} [${target.title}]"
        }
    }
    return hits.toList()
}

private fun normalizeDuplicateText(text: String): String =
    text.lowercase().filter { it.isLetterOrDigit() }

private fun isHighConfidenceDuplicate(
    entryNormalized: String,
    entryTriples: Set<String>,
    targetNormalized: String,
    targetTriples: Set<String>,
): Boolean {
    if (entryNormalized.length < 12 || targetNormalized.isEmpty()) return false
    if (entryNormalized in targetNormalized) return true
    if (entryTriples.size < 8 || targetTriples.isEmpty()) return false
    val shared = entryTriples.count { it in targetTriples }
    return shared * 100L >= entryTriples.size * 70L
}

// Removes only near-exact duplicates of memories or resident prompt blocks so partial overlaps with new progress stay intact.
internal fun pruneHighConfidenceMemoryDuplicates(
    state: CompressedSummaryState,
    memoryTargets: List<MemoryDedupeTarget>,
    residentTargets: List<ResidentPromptTarget>,
): Pair<CompressedSummaryState, Int> {
    if ((memoryTargets.isEmpty() && residentTargets.isEmpty()) ||
        (state.stableFacts.isEmpty() && state.recentEvents.isEmpty())
    ) return state to 0
    val targets = buildList {
        memoryTargets.forEach { target ->
            val norm = normalizeDuplicateText(target.body)
            if (norm.isNotEmpty()) add(norm to norm.windowedToSet(3))
        }
        residentTargets.forEach { target ->
            val norm = normalizeDuplicateText(target.body)
            if (norm.isNotEmpty()) add(norm to norm.windowedToSet(3))
        }
    }
    if (targets.isEmpty()) return state to 0
    fun matchesAny(entry: SummaryEntry): Boolean {
        val norm = normalizeDuplicateText(entry.content)
        if (norm.length < 12) return false
        val triples = norm.windowedToSet(3)
        return targets.any { (targetNorm, targetTriples) ->
            isHighConfidenceDuplicate(norm, triples, targetNorm, targetTriples)
        }
    }
    val keptStable = state.stableFacts.filterNot(::matchesAny)
    val keptRecent = state.recentEvents.filterNot(::matchesAny)
    val removed = (state.stableFacts.size - keptStable.size) + (state.recentEvents.size - keptRecent.size)
    if (removed == 0) return state to 0
    if (keptStable.isEmpty() && keptRecent.isEmpty() && state.openTodos.isEmpty()) return state to 0
    return state.copy(stableFacts = keptStable, recentEvents = keptRecent) to removed
}
