package me.rerere.rikkahub.service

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
