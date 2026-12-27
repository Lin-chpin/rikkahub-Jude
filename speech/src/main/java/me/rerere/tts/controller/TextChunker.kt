package me.rerere.tts.controller

/**
 * Split long text into speakable chunks with basic punctuation-aware grouping.
 */
class TextChunker(
    private val maxChunkLength: Int = 150
) {
    internal fun playbackChunks(
        text: String,
        chunked: Boolean,
        emotion: String?,
        preferStreaming: Boolean,
        playbackSpeed: Float?,
    ): List<TtsChunk> {
        if (text.isBlank()) return emptyList()
        val chunks = if (chunked) split(text) else listOf(TtsChunk(text = text.trim(), index = 0))
        return chunks.map {
            it.copy(emotion = emotion, preferStreaming = preferStreaming, playbackSpeed = playbackSpeed)
        }
    }

    fun split(text: String): List<TtsChunk> {
        if (text.isBlank()) return emptyList()

        val paragraphs = text.split("\n\n")
        val punctuationRegex = "(?<=[。！？，、：;.!?:,\n])".toRegex()

        val chunks = paragraphs.flatMap { paragraph ->
            if (paragraph.isBlank()) emptyList() else {
                paragraph
                    .split(punctuationRegex)
                    .asSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .fold(mutableListOf<StringBuilder>()) { acc, seg ->
                        if (acc.isEmpty() || acc.last().length + seg.length > maxChunkLength) {
                            acc.add(StringBuilder(seg))
                        } else {
                            acc.last().append(seg)
                        }
                        acc
                    }
                    .map { it.toString() }
            }
        }

        return chunks.mapIndexed { index, value ->
            TtsChunk(text = value, index = index)
        }
    }
}

data class TtsChunk(
    val id: java.util.UUID = java.util.UUID.randomUUID(),
    val index: Int,
    val text: String,
    val emotion: String? = null,
    val preferStreaming: Boolean = false,
    val playbackSpeed: Float? = null,
)

