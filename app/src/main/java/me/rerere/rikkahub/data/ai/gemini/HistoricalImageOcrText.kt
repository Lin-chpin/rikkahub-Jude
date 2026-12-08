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
    """这张(?:图|图片|照片)?|那张(?:图|图片|照片)?|上图|上面那张(?:图|图片|照片)?|上一张(?:图|图片|照片)?|前一张(?:图|图片|照片)?|刚才那张(?:图|图片|照片)?|前面那张(?:图|图片|照片)?|最近那张(?:图|图片|照片)?|\b(?:this|that|previous|last)\s+(?:image|screenshot|photo|picture)\b""",
    RegexOption.IGNORE_CASE,
)
private val highDetailVisualReference = Regex(
    """原图|高清|高分辨率|放大|细节|细部|看清|更清楚|读出.{0,8}(?:字|文字)|辨认|\b(?:zoom|closer|high[ -]?res(?:olution)?|details?|read.{0,12}text)\b""",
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
    val supplementedImages: Int = 0,
)

internal class HistoricalImageWarmQueue {
    private val queued = linkedMapOf<String, HistoricalImageCandidate>()

    @Synchronized
    fun enqueue(candidates: List<HistoricalImageCandidate>) {
        val prioritized = linkedMapOf<String, HistoricalImageCandidate>()
        // Callers preserve message order, so reversing it keeps recent requests ahead of older work.
        for (candidate in candidates.asReversed()) {
            val previous = prioritized[candidate.url] ?: queued.remove(candidate.url)
            prioritized[candidate.url] = merge(previous, candidate)
        }
        queued.forEach { (url, candidate) -> prioritized.putIfAbsent(url, candidate) }
        queued.clear()
        queued.putAll(prioritized)
    }

    @Synchronized
    fun takeNext(): HistoricalImageCandidate? {
        val url = queued.keys.firstOrNull() ?: return null
        return queued.remove(url)
    }

    @Synchronized
    fun isEmpty(): Boolean = queued.isEmpty()

    private fun merge(
        previous: HistoricalImageCandidate?,
        incoming: HistoricalImageCandidate,
    ): HistoricalImageCandidate = HistoricalImageCandidate(
        url = incoming.url,
        useOcr = previous?.useOcr == true || incoming.useOcr,
        needsThumbnail = previous?.needsThumbnail == true || incoming.needsThumbnail,
    )
}

private data class HistoricalImagePosition(val message: Int, val part: Int, val toolOutputPart: Int? = null)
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
    val supplementUrl = messages.historicalImageSupplementUrl(protectReferencedImages)
    for (slot in messages.historicalImageSlots(includeBoundaryUserImages = true).asReversed()) {
        val url = slot.image.url
        if (!url.startsWith("file://")) continue
        val previous = candidates[url]
        if (previous == null && candidates.size >= MAX_HISTORICAL_IMAGE_CANDIDATES) continue
        candidates[url] = HistoricalImageCandidate(
            url,
            useOcr = slot.useOcr || previous?.useOcr == true,
            needsThumbnail = !slot.useOcr || previous?.needsThumbnail == true || url == supplementUrl,
        )
    }
    return candidates.values.toList().asReversed()
}

internal fun List<UIMessage>.projectHistoricalImages(
    previews: Map<String, HistoricalImagePreview>,
    protectReferencedImages: Boolean = true,
    supplementImageUrl: String? = historicalImageSupplementUrl(protectReferencedImages),
): HistoricalImageProjection {
    val slots = historicalImageSlots()
    if (slots.isEmpty()) return HistoricalImageProjection(this)
    var remaining = HISTORICAL_IMAGE_BASE64_BUDGET
    var replacedImages = 0
    var omittedImages = 0
    val replacements = mutableMapOf<HistoricalImagePosition, UIMessagePart>()
    // Older messages keep their allocation when later images or OCR results arrive.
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
        replacements[slot.position] = part
    }
    val projected = mapIndexed { messageIndex, message ->
        val messageReplacements = replacements.filterKeys { it.message == messageIndex }
        if (messageReplacements.isEmpty()) return@mapIndexed message
        message.copy(
            parts = message.parts.mapIndexed { partIndex, part ->
                messageReplacements[HistoricalImagePosition(messageIndex, partIndex)]
                    ?: if (part is UIMessagePart.Tool) {
                        val output = part.output.mapIndexed { outputIndex, outputPart ->
                            messageReplacements[HistoricalImagePosition(messageIndex, partIndex, outputIndex)] ?: outputPart
                        }
                        if (output == part.output) part else part.copy(output = output)
                    } else {
                        part
                    }
            },
        )
    }.toMutableList()

    val supplement = slots.firstOrNull { it.image.url == supplementImageUrl }
    val supplementThumbnail = supplementImageUrl?.let { previews[it]?.thumbnailBase64 }
        ?.takeIf { it.isNotEmpty() && it.length <= remaining }
    val boundary = lastUserRequestIndex()
    var supplementedImages = 0
    if (supplement != null && supplementThumbnail != null && boundary >= 0) {
        remaining -= supplementThumbnail.length
        projected[boundary] = projected[boundary].copy(
            parts = projected[boundary].parts + supplement.image.copy(geminiThumbnailBase64 = supplementThumbnail),
        )
        supplementedImages = 1
    }
    return HistoricalImageProjection(
        messages = projected,
        thumbnailBytes = HISTORICAL_IMAGE_BASE64_BUDGET - remaining,
        replacedImages = replacedImages,
        omittedImages = omittedImages,
        supplementedImages = supplementedImages,
    )
}

internal fun historicalImageProjectionUrls(messages: List<UIMessage>): Set<String> =
    messages.historicalImageSlots().mapTo(mutableSetOf()) { it.image.url }

private fun List<UIMessage>.historicalImageSlots(
    includeBoundaryUserImages: Boolean = false,
): List<HistoricalImageSlot> {
    val boundary = lastUserRequestIndex()
    if (isEmpty()) return emptyList()
    val messageIndices = indices
    return buildList {
        for (messageIndex in messageIndices) {
            val message = this@historicalImageSlots[messageIndex]
            if (messageIndex == boundary && message.role == MessageRole.USER) {
                if (includeBoundaryUserImages) {
                    // Warm current attachments for the next turn without projecting over this request.
                    message.parts.forEachIndexed { partIndex, part ->
                        if (part is UIMessagePart.Image) {
                            addHistoricalImageSlot(messageIndex, partIndex, null, part, message.role)
                        }
                    }
                }
                continue
            }
            for (partIndex in message.parts.indices) {
                when (val part = message.parts[partIndex]) {
                    is UIMessagePart.Image -> addHistoricalImageSlot(messageIndex, partIndex, null, part, message.role)
                    is UIMessagePart.Tool -> part.output.forEachIndexed { outputIndex, outputPart ->
                        if (outputPart is UIMessagePart.Image) {
                            addHistoricalImageSlot(messageIndex, partIndex, outputIndex, outputPart, message.role)
                        }
                    }
                    else -> Unit
                }
            }
        }
    }
}

private fun MutableList<HistoricalImageSlot>.addHistoricalImageSlot(
    messageIndex: Int,
    partIndex: Int,
    outputIndex: Int?,
    image: UIMessagePart.Image,
    role: MessageRole,
) {
    if (role != MessageRole.USER && role != MessageRole.ASSISTANT) return
    add(
        HistoricalImageSlot(
            HistoricalImagePosition(messageIndex, partIndex, outputIndex),
            image,
            useOcr = role == MessageRole.USER && image.metadata.isNullOrEmpty() && image.url.startsWith("file://"),
        ),
    )
}

internal fun List<UIMessage>.historicalImageSupplementUrl(protectReferencedImages: Boolean = true): String? {
    if (!protectReferencedImages) return null
    val boundary = lastUserRequestIndex()
    if (boundary <= 0) return null
    val request = this[boundary]
    if (request.parts.any { it is UIMessagePart.Image }) return null
    val text = request.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    if (!visualReference.containsMatchIn(text) ||
        !latestVisualReference.containsMatchIn(text) ||
        !highDetailVisualReference.containsMatchIn(text) ||
        multipleVisualReferences.containsMatchIn(text)
    ) return null
    return historicalImageSlots()
        .asReversed()
        .firstOrNull { it.image.url.startsWith("file://") }
        ?.image?.url
}

private fun List<UIMessage>.lastUserRequestIndex(): Int = indexOfLast { message ->
    message.role == MessageRole.USER && message.parts.any {
        it is UIMessagePart.Text && it.text.isNotBlank() ||
            it is UIMessagePart.Image || it is UIMessagePart.Audio ||
            it is UIMessagePart.Video || it is UIMessagePart.Document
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
