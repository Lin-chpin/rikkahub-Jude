package me.rerere.rikkahub.data.model

import java.io.File
import java.net.URI
import java.security.MessageDigest
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ImageQuoteRef
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.repository.AssistantAlbumLocation
import me.rerere.rikkahub.data.repository.albumLocations
import me.rerere.rikkahub.data.repository.isSentinelImageLocation
import kotlin.uuid.Uuid

internal data class ChatImageMatch(val quote: MessageQuote, val description: String)

private fun MessageNode.chatMessage(): UIMessage? {
    val message = messages.getOrNull(selectIndex) ?: return null
    if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) return null
    if (message.annotations.any {
            it is UIMessageAnnotation.VoiceCallRecord || it is UIMessageAnnotation.VoiceCallImageAttachment ||
                it is UIMessageAnnotation.McpTaskRecord || it is UIMessageAnnotation.HeartbeatToolCalls
        }) return null
    return message
}

// Keep UI lookups free of disk I/O. The canonical root is checked separately before reading.
private fun attachmentPath(url: String): String? {
    if (url.length !in 1..4096 || isSentinelImageLocation(url)) return null
    val path = when {
        url.startsWith("file:", ignoreCase = true) -> {
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            if (uri.rawAuthority != null || uri.rawQuery != null || uri.rawFragment != null) return null
            uri.path ?: return null
        }
        url.startsWith('/') || File(url).isAbsolute -> url.replace('\\', '/')
        else -> return null
    }
    if ('\u0000' in path || '\\' in path || path.startsWith("//")) return null
    val segments = path.split('/')
    if (segments.size < 3 || segments.any { it == ".." || it == "." }) return null
    val folder = segments[segments.lastIndex - 1]
    if (folder != FileFolders.UPLOAD && folder != FileFolders.IMAGES) return null
    val name = segments.last().takeIf { it.isNotBlank() } ?: return null
    return "$folder/$name"
}

private class ChatImageLayout(val node: MessageNode, val message: UIMessage, locations: List<AssistantAlbumLocation>) {
    // The stack shows the first occurrence of each URL. Include duplicates in the digest so
    // removing a neighbor cannot silently move another occurrence into the selected slot.
    val visible = locations.distinctBy { it.imageUrl }
    private val layoutHash by lazy(LazyThreadSafetyMode.NONE) {
        val layout = buildString {
            for (location in locations) {
                append(location.partIndex).append(':').append(location.toolOutputIndex).append(':')
                append(location.toolCallId.orEmpty()).append('\u0000')
                // FilesManager preserves the UUID filename across a change of app data root.
                append(attachmentPath(location.imageUrl)).append('\u0000')
            }
        }
        MessageDigest.getInstance("SHA-256").digest(layout.toByteArray()).toHexString()
    }

    private fun fingerprint(location: AssistantAlbumLocation): String {
        val key = "$layoutHash/${location.partIndex}/${location.toolOutputIndex}"
        return MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).toHexString()
    }

    fun image(location: AssistantAlbumLocation): UIMessagePart.Image {
        val part = message.parts[location.partIndex]
        val outputIndex = location.toolOutputIndex ?: return part as UIMessagePart.Image
        return (part as UIMessagePart.Tool).output[outputIndex] as UIMessagePart.Image
    }

    fun quote(conversationId: Uuid, index: Int): MessageQuote {
        val location = visible[index]
        return MessageQuote(
            sourceConversationId = conversationId,
            sourceNodeId = node.id,
            sourceMessageId = message.id,
            sourceRole = message.role,
            sourceCreatedAt = message.createdAt.toString(),
            bodySnapshot = "[图片]",
            image = ImageQuoteRef(
                partIndex = location.partIndex,
                toolOutputIndex = location.toolOutputIndex,
                toolCallId = location.toolCallId,
                fingerprint = fingerprint(location),
                ordinal = index + 1,
            ),
        )
    }

    fun resolve(ref: ImageQuoteRef): UIMessagePart.Image? {
        val location = visible.firstOrNull {
            it.partIndex == ref.partIndex && it.toolOutputIndex == ref.toolOutputIndex && it.toolCallId == ref.toolCallId
        } ?: return null
        return if (fingerprint(location) == ref.fingerprint) image(location) else null
    }
}

private fun MessageNode.imageLayout(message: UIMessage): ChatImageLayout? {
    val locations = if (message.role == MessageRole.USER) {
        message.parts.mapIndexedNotNull { index, part ->
            (part as? UIMessagePart.Image)?.let { AssistantAlbumLocation(index, null, it.url, null) }
        }
    } else {
        message.albumLocations()
    }
    if (locations.isEmpty()) return null
    val local = locations.filter { location ->
        val tool = message.parts[location.partIndex] as? UIMessagePart.Tool
        (tool == null || (tool.toolCallId.isNotBlank() && '\u0000' !in tool.toolCallId &&
            (tool.approvalState == ToolApprovalState.Auto || tool.approvalState == ToolApprovalState.Approved))) &&
            attachmentPath(location.imageUrl) != null
    }
    return if (local.isEmpty()) null else ChatImageLayout(this, message, local)
}

internal fun Conversation.chatImageQuotes(messageId: Uuid): List<MessageQuote> {
    val node = messageNodes.firstOrNull { it.messages.getOrNull(it.selectIndex)?.id == messageId } ?: return emptyList()
    val layout = node.imageLayout(node.chatMessage() ?: return emptyList()) ?: return emptyList()
    return layout.visible.indices.map { layout.quote(id, it) }
}

/** Resolves the selected version, including archived nodes. Check chatImageFile before reading its bytes. */
fun Conversation.resolveChatImage(quote: MessageQuote): UIMessagePart.Image? {
    val ref = quote.image ?: return null
    if (quote.sourceConversationId != id) return null
    val node = messageNodes.firstOrNull { it.id == quote.sourceNodeId } ?: return null
    val message = node.chatMessage() ?: return null
    if (message.id != quote.sourceMessageId || message.role != quote.sourceRole) return null
    return node.imageLayout(message)?.resolve(ref)
}

internal fun Conversation.chatImageFile(quote: MessageQuote, filesDir: File): File? {
    val image = resolveChatImage(quote) ?: return null
    return image.checkedChatImageFile(filesDir)
}

internal fun UIMessagePart.Image.checkedChatImageFile(filesDir: File): File? {
    val relativePath = attachmentPath(url) ?: return null
    return runCatching {
        val source = if (url.startsWith("file:", ignoreCase = true)) File(URI(url)) else File(url)
        val root = filesDir.canonicalFile
        val expected = root.resolve(relativePath)
        if (source.parentFile?.parentFile?.canonicalFile != root || source.canonicalFile != expected) return null
        expected.takeIf { it.isFile && it.canRead() && it.length() > 0L }
    }.getOrNull()
}

private fun String.readObject(): JsonObject? {
    if (length > 65_536) return null
    return runCatching { Json.parseToJsonElement(this) as? JsonObject }.getOrNull()
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun UIMessagePart.Tool.imagePrompts(): Map<Int, String> {
    val args = input.readObject() ?: return emptyMap()
    val outputs = output.indices.filter { output[it] is UIMessagePart.Image }
    val prompts = args["images"] as? JsonArray
        ?: return args.string("prompt")?.let { prompt -> outputs.associateWith { prompt } }.orEmpty()
    // Failed slots produce no image. If an album deletion broke the mapping, drop this hint.
    val summary = (output.firstOrNull() as? UIMessagePart.Text)?.text?.readObject()
    val slots = summary?.get("slots") as? JsonArray
    val successes = slots?.mapNotNull {
        val slot = it as? JsonObject ?: return@mapNotNull null
        if ((slot["success"] as? JsonPrimitive)?.booleanOrNull != true) return@mapNotNull null
        (slot["index"] as? JsonPrimitive)?.intOrNull?.minus(1)
    } ?: prompts.indices.toList()
    if (successes.size != outputs.size) return emptyMap()
    return buildMap {
        outputs.forEachIndexed { index, outputIndex ->
            val prompt = (prompts.getOrNull(successes[index]) as? JsonObject)?.string("prompt")
            if (prompt != null) put(outputIndex, prompt)
        }
    }
}

private fun UIMessage.chatText(): String = buildString {
    for (part in parts) {
        if (part !is UIMessagePart.Text) continue
        if (length >= 4096) break
        append(part.text.take(4096 - length)).append(' ')
    }
}

private data class ImageHit(
    val layout: ChatImageLayout,
    val index: Int,
    val score: Int,
    val description: String,
)

private val searchSeparators = Regex("[\\s,，、]+")
private val hitOrder = compareByDescending<ImageHit> { it.score }.thenByDescending { it.layout.message.createdAt }

private fun Conversation.nearbyText(position: Int, role: MessageRole): String {
    fun adjacent(index: Int, expected: MessageRole): String {
        val node = messageNodes.getOrNull(index) ?: return ""
        if (node.id in compressedMessageNodeIds) return ""
        val message = node.chatMessage() ?: return ""
        if (message.role != expected || message.parts.any { it is UIMessagePart.Image }) return ""
        return message.chatText()
    }
    // Never count a later user question as evidence for the preceding image.
    val before = adjacent(position - 1, MessageRole.USER)
    return if (role == MessageRole.USER) before + adjacent(position + 1, MessageRole.ASSISTANT) else before
}

private fun ChatImageLayout.match(
    index: Int,
    terms: List<String>,
    ownText: String,
    nearby: String,
    prompts: MutableMap<Int, Map<Int, String>>,
    cachedOcr: ((UIMessagePart.Image) -> String?)?,
): ImageHit? {
    if (terms.isEmpty()) return ImageHit(this, index, 0, "聊天图片")
    val location = visible[index]
    val image = image(location)
    val prompt = location.toolOutputIndex?.let { output ->
        prompts.getOrPut(location.partIndex) {
            (message.parts[location.partIndex] as UIMessagePart.Tool).imagePrompts()
        }[output]
    }
    val caption = listOfNotNull(
        image.metadata?.string("description"), image.metadata?.string("alt"), prompt
    ).joinToString(" ")
    val ocr by lazy(LazyThreadSafetyMode.NONE) { cachedOcr?.invoke(image).orEmpty() }
    var score = 0
    var weakest = 4
    for (term in terms) {
        val weight = when {
            caption.contains(term, ignoreCase = true) -> 4
            ownText.contains(term, ignoreCase = true) -> 3
            ocr.contains(term, ignoreCase = true) -> 2
            nearby.contains(term, ignoreCase = true) -> 1
            else -> return null
        }
        score += weight
        weakest = minOf(weakest, weight)
    }
    // Report the least direct evidence needed for a match, without disclosing the original text.
    val description = when (weakest) {
        4 -> "图片描述或绘图要求匹配"
        3 -> "同条消息文字匹配"
        2 -> "缓存的图片文字匹配"
        else -> "附近对话匹配"
    }
    return ImageHit(this, index, score, description)
}

/** The caller supplies the branch up to the current turn. Never warm OCR or retain a stale index. */
internal fun Conversation.searchChatImages(
    query: String,
    sender: MessageRole?,
    fromDate: String?,
    toDate: String?,
    limit: Int = 3,
    cachedOcr: ((UIMessagePart.Image) -> String?)? = null,
): List<ChatImageMatch> {
    val count = limit.coerceIn(0, 3)
    if (count == 0 || query.length > 256) return emptyList()
    val from = fromDate?.takeIf { it.isNotBlank() }?.let {
        runCatching { LocalDate.parse(it) }.getOrNull() ?: return emptyList()
    }
    val to = toDate?.takeIf { it.isNotBlank() }?.let {
        runCatching { LocalDate.parse(it) }.getOrNull() ?: return emptyList()
    }
    val terms = query.split(searchSeparators).filter(String::isNotBlank).distinct()
    val hits = mutableListOf<ImageHit>()
    for (position in messageNodes.indices.reversed()) {
        val node = messageNodes[position]
        if (node.id in compressedMessageNodeIds) continue
        val message = node.chatMessage() ?: continue
        if (sender != null && message.role != sender) continue
        if (from != null && message.createdAt.date < from || to != null && message.createdAt.date > to) continue
        val layout = node.imageLayout(message) ?: continue
        val ownText = if (terms.isEmpty()) "" else message.chatText()
        val neighbor = if (terms.isEmpty()) "" else nearbyText(position, message.role)
        val prompts = mutableMapOf<Int, Map<Int, String>>()
        for (index in layout.visible.indices) {
            val hit = layout.match(index, terms, ownText, neighbor, prompts, cachedOcr) ?: continue
            if (hits.size == count && hitOrder.compare(hit, hits.last()) >= 0) continue
            hits.add(hit)
            hits.sortWith(hitOrder)
            if (hits.size > count) hits.removeAt(count)
        }
    }
    return hits.map { hit -> ChatImageMatch(hit.layout.quote(id, hit.index), hit.description) }
}
