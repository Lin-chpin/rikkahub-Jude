package me.rerere.rikkahub.data.repository

import java.security.MessageDigest
import java.net.URI
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.IMAGE_GENERATION_TOOL_NAME
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

internal const val ASSISTANT_IMAGE_REMOVED = "[图片已删除]"
internal const val IMAGE_TOOL_OUTPUT_REMOVED = "图片已被用户删除。"

@ConsistentCopyVisibility
data class AssistantAlbumImage internal constructor(
    val assistantId: Uuid,
    val conversationId: Uuid,
    val conversationTitle: String,
    val nodeId: Uuid,
    val messageId: Uuid,
    val variantIndex: Int,
    val createdAt: LocalDateTime,
    internal val location: AssistantAlbumLocation,
    internal val layout: List<AssistantAlbumLocation>,
) {
    val imageUrl: String get() = location.imageUrl
    val partIndex: Int get() = location.partIndex
    val toolOutputIndex: Int? get() = location.toolOutputIndex
    val toolCallId: String? get() = location.toolCallId
    val stableKey: String = run {
        val generation = location.toolCallId?.takeIf(String::isNotBlank) ?: "part-${location.partIndex}"
        val occurrence = layout.takeWhile { it != location }.count {
            it.imageUrl == imageUrl && (it.toolCallId?.takeIf(String::isNotBlank) ?: "part-${it.partIndex}") == generation
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(imageUrl.toByteArray()).toHexString()
        "$conversationId/$nodeId/$messageId/$variantIndex/$generation/$digest/$occurrence"
    }
}

class AssistantAlbumBusyException : IllegalStateException()

internal data class AssistantAlbumLocation(
    val partIndex: Int,
    val toolOutputIndex: Int?,
    val imageUrl: String,
    val toolCallId: String?,
)

internal const val SENTINEL_CAPTURE_DIRECTORY = "sentinel_captures"
private const val LEGACY_IMAGE_DIRECTORY = "images"
private const val SENTINEL_CAPTURE_PREFIX = "sentinel-"

/** Sentinel evidence is stored outside normal image folders and must never enter media catalogs. */
internal fun isSentinelImageLocation(imageUrl: String): Boolean {
    val path = imagePath(imageUrl)
    val segments = path.split('/')
    return SENTINEL_CAPTURE_DIRECTORY in segments ||
        segments.lastOrNull()?.startsWith(SENTINEL_CAPTURE_PREFIX, ignoreCase = true) == true
}

internal fun isLegacySentinelImageLocation(imageUrl: String): Boolean {
    val segments = imagePath(imageUrl).split('/')
    val imageIndex = segments.indexOfLast { it.equals(LEGACY_IMAGE_DIRECTORY, ignoreCase = true) }
    return imageIndex >= 0 && segments.getOrNull(imageIndex + 1)
        ?.startsWith(SENTINEL_CAPTURE_PREFIX, ignoreCase = true) == true
}

internal fun isLocalSentinelCapture(imageUrl: String): Boolean {
    if (!imageUrl.startsWith("file:", ignoreCase = true) && ':' in imageUrl) return false
    val path = imagePath(imageUrl)
    return SENTINEL_CAPTURE_DIRECTORY in path.split('/') || isLegacySentinelImageLocation(imageUrl)
}

private fun imagePath(imageUrl: String): String =
    runCatching { URI(imageUrl).path ?: imageUrl }
        .getOrElse { imageUrl.substringBefore('?').substringBefore('#') }
        .replace('\\', '/')

internal fun UIMessage.albumLocations(): List<AssistantAlbumLocation> {
    if (role != MessageRole.ASSISTANT) return emptyList()
    return buildList {
        parts.forEachIndexed { partIndex, part ->
            when (part) {
                is UIMessagePart.Image -> if (!isSentinelImageLocation(part.url)) {
                    add(AssistantAlbumLocation(partIndex, null, part.url, null))
                }
                is UIMessagePart.Tool -> if (part.toolName == IMAGE_GENERATION_TOOL_NAME) {
                    part.output.forEachIndexed { outputIndex, output ->
                        if (output is UIMessagePart.Image && !isSentinelImageLocation(output.url)) {
                            add(AssistantAlbumLocation(partIndex, outputIndex, output.url, part.toolCallId))
                        }
                    }
                }
                else -> Unit
            }
        }
    }
}

internal fun UIMessage.withoutLegacySentinelImageReferences(): UIMessage {
    var changed = false
    val sanitized = parts.mapNotNull { part ->
        when (part) {
            is UIMessagePart.Image -> if (isLegacySentinelImageLocation(part.url)) {
                changed = true
                null
            } else {
                part
            }

            is UIMessagePart.Tool -> {
                val output = part.output.filterNot { item ->
                    (item as? UIMessagePart.Image)?.url?.let(::isLegacySentinelImageLocation) == true
                }
                if (output.size == part.output.size) {
                    part
                } else {
                    changed = true
                    part.copy(output = output.ifEmpty { listOf(UIMessagePart.Text("哨兵截图已清理。")) })
                }
            }

            else -> part
        }
    }
    return if (changed) copy(parts = sanitized) else this
}

internal fun UIMessage.matchesAlbumImage(image: AssistantAlbumImage): Boolean {
    // A neighboring deletion can move an identical URL into this slot. Require the original layout.
    return id == image.messageId && image.location in image.layout && albumLocations() == image.layout
}

internal fun Conversation.removeAlbumImage(image: AssistantAlbumImage): Conversation? {
    if (id != image.conversationId || assistantId != image.assistantId) return null
    val nodeIndex = messageNodes.indexOfFirst { it.id == image.nodeId }
    val node = messageNodes.getOrNull(nodeIndex) ?: return null
    val message = node.messages.getOrNull(image.variantIndex)?.takeIf { it.matchesAlbumImage(image) } ?: return null
    val parts = message.parts.toMutableList()
    val outputIndex = image.toolOutputIndex
    parts[image.partIndex] = if (outputIndex == null) {
        UIMessagePart.Text(ASSISTANT_IMAGE_REMOVED)
    } else {
        val tool = parts[image.partIndex] as UIMessagePart.Tool
        val remaining = tool.output.toMutableList().apply { removeAt(outputIndex) }
        tool.copy(output = if (remaining.any { it is UIMessagePart.Image }) remaining else {
            listOf(UIMessagePart.Text(IMAGE_TOOL_OUTPUT_REMOVED))
        })
    }
    val messages = node.messages.toMutableList().apply { set(image.variantIndex, message.copy(parts = parts)) }
    val nodes = messageNodes.toMutableList().apply { set(nodeIndex, node.copy(messages = messages)) }
    val wasCompressed = node.id in activeCompressedMessageNodeIds
    return copy(
        messageNodes = nodes,
        compressedSummary = if (wasCompressed) null else compressedSummary,
        compressedSummaryStateJson = if (wasCompressed) null else compressedSummaryStateJson,
        compressedMessageNodeIds = if (wasCompressed) emptySet() else compressedMessageNodeIds,
    )
}
