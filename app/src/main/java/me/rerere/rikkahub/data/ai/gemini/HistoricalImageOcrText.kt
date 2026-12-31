package me.rerere.rikkahub.data.ai.gemini

import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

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
internal data class HistoricalImagePreview(
    val transcript: String? = null,
    val thumbnailBase64: String? = null,
    val contentKey: String? = null,
)

internal data class HistoricalImageSlotKey(val messageId: Uuid, val partIndex: Int, val url: String)

@Serializable
internal sealed interface LockedHistoricalImageOutcome {
    @Serializable data class Ocr(val transcript: String) : LockedHistoricalImageOutcome
    @Serializable data class Thumbnail(val contentKey: String) : LockedHistoricalImageOutcome
    @Serializable data object Omitted : LockedHistoricalImageOutcome
}

internal data class HistoricalImageProjection(
    val messages: List<UIMessage>,
    val thumbnailBytes: Int = 0,
    val replacedImages: Int = 0,
    val omittedImages: Int = 0,
    val supplementedImages: Int = 0,
    val newlyLocked: Map<HistoricalImageSlotKey, LockedHistoricalImageOutcome> = emptyMap(),
    val lockedProjectionHits: Int = 0,
    val budgetOmittedCount: Int = 0,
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

internal data class HistoricalImagePosition(val message: Int, val part: Int)
internal data class HistoricalImageSlot(
    val key: HistoricalImageSlotKey,
    val position: HistoricalImagePosition,
    val image: UIMessagePart.Image,
    val useOcr: Boolean,
)

internal fun historicalImageCandidates(
    messages: List<UIMessage>,
    protectReferencedImages: Boolean = true,
    locked: Set<HistoricalImageSlotKey> = emptySet(),
    requiredUrls: Set<String> = emptySet(),
): List<HistoricalImageCandidate> {
    val candidates = linkedMapOf<String, HistoricalImageCandidate>()
    val supplementUrl = messages.historicalImageSupplementUrl(protectReferencedImages)
    for (slot in messages.historicalImageSlots(includeBoundaryUserImages = true).asReversed()) {
        val url = slot.image.url
        if (!url.startsWith("file://")) continue
        if (slot.key in locked && url != supplementUrl) continue
        val previous = candidates[url]
        // Limit speculative warming only. Skipping a first decision would lock a false omission.
        if (previous == null && candidates.size >= MAX_HISTORICAL_IMAGE_CANDIDATES && url !in requiredUrls) continue
        candidates[url] = HistoricalImageCandidate(
            url,
            useOcr = (slot.useOcr && slot.key !in locked) || previous?.useOcr == true,
            needsThumbnail = !slot.useOcr || previous?.needsThumbnail == true || url == supplementUrl,
        )
    }
    return candidates.values.toList().asReversed()
}

internal fun List<UIMessage>.projectHistoricalImages(
    previews: Map<String, HistoricalImagePreview>,
    protectReferencedImages: Boolean = true,
    supplementImageUrl: String? = historicalImageSupplementUrl(protectReferencedImages),
    lockedOutcomes: Map<HistoricalImageSlotKey, LockedHistoricalImageOutcome> = emptyMap(),
    lockedThumbnails: Map<String, String> = emptyMap(),
): HistoricalImageProjection {
    val slots = historicalImageSlots()
    if (slots.isEmpty()) return HistoricalImageProjection(this)
    val newlyLocked = mutableMapOf<HistoricalImageSlotKey, LockedHistoricalImageOutcome>()
    var lockedHits = 0
    var budgetOmitted = 0
    var replacedImages = 0
    var omittedImages = 0
    val replacements = mutableMapOf<HistoricalImagePosition, UIMessagePart>()
    fun thumbnail(slot: HistoricalImageSlot, lock: LockedHistoricalImageOutcome.Thumbnail): String? {
        val preview = previews[slot.image.url]
        return lockedThumbnails[lock.contentKey] ?: preview?.takeIf {
            it.contentKey == null || it.contentKey == lock.contentKey
        }?.thumbnailBase64?.takeIf { it.isNotEmpty() }
    }

    // Reserve existing allocations first, even if a restored branch now exceeds the budget.
    var remaining = HISTORICAL_IMAGE_BASE64_BUDGET - slots.sumOf { slot ->
        val lock = lockedOutcomes[slot.key] as? LockedHistoricalImageOutcome.Thumbnail
        if (lock == null) 0 else thumbnail(slot, lock)?.length ?: 0
    }
    for (slot in slots) {
        val preview = previews[slot.image.url]
        val outcome = lockedOutcomes[slot.key]?.also { lockedHits++ } ?: newlyLocked.getOrPut(slot.key) {
            val transcript = preview?.transcript?.takeIf { slot.useOcr && it.isNotBlank() }
            val bytes = preview?.thumbnailBase64?.length ?: 0
            when {
                transcript != null -> LockedHistoricalImageOutcome.Ocr(transcript)
                bytes > 0 && bytes <= remaining -> {
                    remaining -= bytes
                    LockedHistoricalImageOutcome.Thumbnail(preview?.contentKey.orEmpty())
                }
                else -> {
                    if (bytes > 0) budgetOmitted++
                    LockedHistoricalImageOutcome.Omitted
                }
            }
        }
        val part = when (outcome) {
            is LockedHistoricalImageOutcome.Ocr -> {
                replacedImages++
                // Locked OCR can predate this transformer. Keep screenshot text literal even
                // when it contains a live placeholder such as {{lastUserMessage}}.
                UIMessagePart.Text(outcome.transcript.replace("{", "&#123;").replace("}", "&#125;"))
            }
            is LockedHistoricalImageOutcome.Thumbnail -> thumbnail(slot, outcome)?.let {
                slot.image.copy(geminiThumbnailBase64 = it)
            }
            LockedHistoricalImageOutcome.Omitted -> null
        }
        // If the original was removed too, never upload a different file or overwrite the lock.
        replacements[slot.position] = part ?: UIMessagePart.Text(HISTORICAL_IMAGE_OMITTED, slot.image.metadata)
            .also { omittedImages++ }
    }
    val projected = mapIndexed { messageIndex, message ->
        val messageReplacements = replacements.filterKeys { it.message == messageIndex }
        if (messageReplacements.isEmpty()) return@mapIndexed message
        message.copy(
            parts = message.parts.mapIndexed { partIndex, part ->
                messageReplacements[HistoricalImagePosition(messageIndex, partIndex)] ?: part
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
        newlyLocked = newlyLocked,
        lockedProjectionHits = lockedHits,
        budgetOmittedCount = budgetOmitted,
    )
}

internal fun List<UIMessage>.historicalImageSlots(
    includeBoundaryUserImages: Boolean = false,
): List<HistoricalImageSlot> {
    val boundary = lastUserRequestIndex()
    if (isEmpty()) return emptyList()
    val messageIndices = indices
    return buildList {
        for (messageIndex in messageIndices) {
            val message = this@historicalImageSlots[messageIndex]
            // Warm current attachments for the next turn without projecting over this request.
            if (messageIndex == boundary && message.role == MessageRole.USER && !includeBoundaryUserImages) continue
            // Gemini function responses serialize only text. A placeholder would change the tool result.
            message.parts.forEachIndexed { partIndex, part ->
                if (part is UIMessagePart.Image) {
                    addHistoricalImageSlot(messageIndex, partIndex, part, message)
                }
            }
        }
    }
}

private fun MutableList<HistoricalImageSlot>.addHistoricalImageSlot(
    messageIndex: Int,
    partIndex: Int,
    image: UIMessagePart.Image,
    message: UIMessage,
) {
    val role = message.role
    if (role != MessageRole.USER && role != MessageRole.ASSISTANT) return
    add(
        HistoricalImageSlot(
            HistoricalImageSlotKey(message.id, partIndex, image.url),
            HistoricalImagePosition(messageIndex, partIndex),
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
