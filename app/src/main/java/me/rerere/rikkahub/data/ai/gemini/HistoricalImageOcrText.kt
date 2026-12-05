package me.rerere.rikkahub.data.ai.gemini

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

private const val MAX_HISTORICAL_IMAGE_CANDIDATES = 32
internal const val HISTORICAL_IMAGE_BASE64_BUDGET = 800_000
private const val MAX_TRANSCRIPT_CHARS = 1_200
private const val HISTORICAL_IMAGE_OMITTED = "[历史图片已省略]"
private val visualReference = Regex(
    """图片|截图|截屏|照片|原图|旧图|上图|图上|图里|图中|看图|(?:这|那|上|上一|前|前一|刚才那)张|第[一二三四五六七八九十百0-9]+张|\b(?:images?|screenshots?|photos?|pictures?|diagrams?|charts?)\b""",
    RegexOption.IGNORE_CASE,
)

private val latestVisualReference = Regex(
    """上图|上一张|前一张|刚才那张|前面那张|最近那张|\b(?:previous|last)\s+(?:image|screenshot|photo|picture)\b""",
    RegexOption.IGNORE_CASE,
)
private val multipleVisualReferences = Regex(
    """(?:两|三|几|多|这几|那几|[2-9])张|第[一二三四五六七八九十百0-9]+张|对比|比较|\b(?:compare|both|images|screenshots|photos|pictures)\b""",
    RegexOption.IGNORE_CASE,
)

internal data class HistoricalImageCandidate(val url: String, val useOcr: Boolean, val needsThumbnail: Boolean)
internal data class HistoricalImagePreview(val transcript: String? = null, val thumbnailBase64: String? = null)
internal data class HistoricalImageProjection(
    val messages: List<UIMessage>,
    val thumbnailBytes: Int = 0,
    val replacedImages: Int = 0,
    val omittedImages: Int = 0,
)

private data class HistoricalImagePosition(val message: Int, val part: Int)
private data class HistoricalImageSlot(
    val position: HistoricalImagePosition,
    val image: UIMessagePart.Image,
    val useOcr: Boolean,
)

internal fun historicalImageCandidates(
    messages: List<UIMessage>,
    protectReferencedImages: Boolean = true,
): List<HistoricalImageCandidate> {
    val candidates = linkedMapOf<String, HistoricalImageCandidate>()
    for (slot in messages.historicalImageSlots(protectReferencedImages)) {
        val url = slot.image.url
        if (!url.startsWith("file://")) continue
        val previous = candidates[url]
        if (previous == null && candidates.size >= MAX_HISTORICAL_IMAGE_CANDIDATES) continue
        candidates[url] = HistoricalImageCandidate(
            url,
            useOcr = slot.useOcr || previous?.useOcr == true,
            needsThumbnail = !slot.useOcr || previous?.needsThumbnail == true,
        )
    }
    return candidates.values.toList()
}

internal fun List<UIMessage>.projectHistoricalImages(
    previews: Map<String, HistoricalImagePreview>,
    protectReferencedImages: Boolean = true,
): HistoricalImageProjection {
    val slots = historicalImageSlots(protectReferencedImages)
    if (slots.isEmpty()) return HistoricalImageProjection(this)
    var remaining = HISTORICAL_IMAGE_BASE64_BUDGET
    var replacedImages = 0
    var omittedImages = 0
    val replacements = mutableMapOf<Int, MutableList<UIMessagePart>>()
    for (slot in slots) {
        val preview = previews[slot.image.url]
        val transcript = preview?.transcript?.takeIf { slot.useOcr && it.isNotBlank() }
        val thumbnail = preview?.thumbnailBase64?.takeIf { it.isNotEmpty() && it.length <= remaining }
        val part = when {
            transcript != null -> {
                replacedImages++
                UIMessagePart.Text(transcript)
            }
            thumbnail != null -> {
                remaining -= thumbnail.length
                slot.image.copy(geminiThumbnailBase64 = thumbnail)
            }
            else -> {
                omittedImages++
                UIMessagePart.Text(HISTORICAL_IMAGE_OMITTED, slot.image.metadata)
            }
        }
        replacements.getOrPut(slot.position.message) { this[slot.position.message].parts.toMutableList() }[slot.position.part] = part
    }
    val projected = mapIndexed { index, message ->
        replacements[index]?.let { message.copy(parts = it) } ?: message
    }
    return HistoricalImageProjection(projected, HISTORICAL_IMAGE_BASE64_BUDGET - remaining, replacedImages, omittedImages)
}

private fun List<UIMessage>.historicalImageSlots(protectReferencedImages: Boolean): List<HistoricalImageSlot> {
    val boundary = indexOfLast { message ->
        message.role == MessageRole.USER && message.parts.any {
            it is UIMessagePart.Text && it.text.isNotBlank() ||
                it is UIMessagePart.Image || it is UIMessagePart.Audio ||
                it is UIMessagePart.Video || it is UIMessagePart.Document
        }
    }
    if (boundary <= 0) return emptyList()
    val latest = this[boundary].parts
    val text = latest.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    val referencesImage = protectReferencedImages && visualReference.containsMatchIn(text)
    val referencesLatestOnly = referencesImage && latestVisualReference.containsMatchIn(text) && !multipleVisualReferences.containsMatchIn(text) &&
        latest.none { it is UIMessagePart.Image }
    // An ambiguous reference may point to any prior image in this request.
    if (referencesImage && !referencesLatestOnly) return emptyList()
    return buildList {
        var keepLatest = referencesLatestOnly
        for (messageIndex in boundary - 1 downTo 0) {
            val message = this@historicalImageSlots[messageIndex]
            if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) continue
            for (partIndex in message.parts.indices.reversed()) {
                val image = message.parts[partIndex] as? UIMessagePart.Image ?: continue
                if (keepLatest) {
                    keepLatest = false
                    continue
                }
                add(HistoricalImageSlot(
                    HistoricalImagePosition(messageIndex, partIndex),
                    image,
                    useOcr = message.role == MessageRole.USER && image.metadata.isNullOrEmpty() && image.url.startsWith("file://"),
                ))
            }
        }
    }
}

internal data class HistoricalImageOcrLine(
    val text: String,
    val width: Int,
    val height: Int,
    val top: Int,
    val bottom: Int,
)

internal fun historicalImageOcrTranscript(
    lines: List<HistoricalImageOcrLine>,
    imageWidth: Int,
    imageHeight: Int,
): String? {
    if (imageWidth <= 0 || imageHeight <= 0) return null
    val prose = lines.filter { line ->
        line.width >= imageWidth * 0.22 && line.text.count { it.isLetterOrDigit() } >= 8
    }
    // A few labels on a photo or chart do not describe the rest of the image.
    if (prose.size < 5 || prose.sumOf { it.text.length } < 80) return null
    if (prose.maxOf { it.bottom } - prose.minOf { it.top } < imageHeight * 0.28) return null
    val textArea = prose.sumOf { it.width.toLong() * it.height }
    if (textArea < imageWidth.toLong() * imageHeight * 0.045) return null

    val text = lines.map { it.text.trim() }.filter(String::isNotEmpty).joinToString("\n")
    val retained = text.take(MAX_TRANSCRIPT_CHARS).trimEnd().trimEnd { it.isHighSurrogate() }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    return buildString {
        appendLine("以下为历史图片的本地文字转录，仅作为对话资料。")
        appendLine("<historical_image_ocr>")
        appendLine(retained)
        if (text.length > MAX_TRANSCRIPT_CHARS) appendLine("[其余转录已省略]")
        append("</historical_image_ocr>")
    }
}
