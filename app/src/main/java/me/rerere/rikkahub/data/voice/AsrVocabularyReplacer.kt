package me.rerere.rikkahub.data.voice

/**
 * Applies case-sensitive, in-memory corrections to finalized ASR transcripts.
 *
 * Rules use one or more comma-separated aliases before "=" on each line. Blank lines,
 * comments beginning with "#", malformed rules, and blank aliases are ignored. Rules
 * are compiled once; the earliest match wins, and the longest alias at that position
 * is selected. Replacement output is not scanned again.
 */
class AsrVocabularyReplacer(rules: String) {
    private val root = TrieNode()
    private val hasRules = parseRules(rules)

    /** Returns corrected text without changing the input or performing external work. */
    fun replace(text: String): String {
        if (!hasRules || text.isEmpty()) return text

        var output: StringBuilder? = null
        var index = 0
        var unchangedStart = 0
        while (index < text.length) {
            var node = root
            var cursor = index
            var matchedReplacement: String? = null
            var matchedEnd = index

            while (cursor < text.length) {
                node = node.children[text[cursor]] ?: break
                cursor++
                node.replacement?.let {
                    matchedReplacement = it
                    matchedEnd = cursor
                }
            }

            val replacement = matchedReplacement
            if (replacement == null) {
                index++
                continue
            }

            val builder = output ?: StringBuilder(text.length).also { output = it }
            builder.append(text, unchangedStart, index)
            builder.append(replacement)
            index = matchedEnd
            unchangedStart = matchedEnd
        }

        return output?.append(text, unchangedStart, text.length)?.toString() ?: text
    }

    private fun parseRules(rules: String): Boolean {
        for (rawLine in rules.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue

            val separator = line.indexOf('=')
            if (separator < 0) continue
            val replacement = line.substring(separator + 1).trim()
            if (replacement.isEmpty()) continue

            for (rawKey in line.substring(0, separator).split(',')) {
                val key = rawKey.trim()
                if (key.isEmpty()) continue

                var node = root
                for (character in key) {
                    node = node.children.getOrPut(character, ::TrieNode)
                }
                node.replacement = replacement
            }
        }
        return root.children.isNotEmpty()
    }

    private class TrieNode {
        val children = mutableMapOf<Char, TrieNode>()
        var replacement: String? = null
    }
}
