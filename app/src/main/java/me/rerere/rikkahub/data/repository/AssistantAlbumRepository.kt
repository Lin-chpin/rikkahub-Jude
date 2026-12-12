package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.dao.AssistantAlbumMessageRow
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

class AssistantAlbumRepository(private val messageNodes: MessageNodeDAO) {
    fun observeAllAlbumGroups(): Flow<List<AssistantAlbumGroup>> =
        messageNodes.observeAllAssistantAlbumMessages()
            .distinctUntilChanged()
            .map(::projectAssistantAlbumGroups)
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun observeImages(assistantId: Uuid): Flow<List<AssistantAlbumImage>> =
        messageNodes.observeAssistantAlbumMessages(assistantId.toString())
            .distinctUntilChanged()
            .map(::projectAssistantAlbum)
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    fun observeGeneratedImageUrls(): Flow<Set<String>> =
        messageNodes.observeAlbumMessageCandidates()
            .distinctUntilChanged()
            .map { rows ->
                buildSet {
                    rows.forEach { serialized ->
                        decodeAlbumMessages(serialized).forEach { message ->
                            message.albumLocations().forEach { add(it.imageUrl) }
                        }
                    }
                }
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    suspend fun generatedImageUrls(): Set<String> = observeGeneratedImageUrls().first()
}

internal fun projectAssistantAlbum(rows: List<AssistantAlbumMessageRow>): List<AssistantAlbumImage> =
    rows.flatMap { it.albumImages() }.sortedWith(
        compareByDescending<AssistantAlbumImage> { it.createdAt }
            .thenBy { it.conversationId }.thenBy { it.nodeId }.thenBy { it.variantIndex }
            .thenBy { it.partIndex }.thenBy { it.toolOutputIndex ?: -1 },
    )

internal fun decodeAlbumMessages(serialized: String): List<UIMessage> = try {
    JsonInstant.decodeFromString<List<UIMessage>>(serialized)
} catch (_: IllegalArgumentException) {
    emptyList()
}

internal fun AssistantAlbumMessageRow.albumImages(): List<AssistantAlbumImage> {
    val owner = Uuid.parseOrNull(assistantId) ?: return emptyList()
    val conversation = Uuid.parseOrNull(conversationId) ?: return emptyList()
    val node = Uuid.parseOrNull(nodeId) ?: return emptyList()
    return decodeAlbumMessages(messages).flatMapIndexed { variantIndex, message ->
        val layout = message.albumLocations()
        layout.map { location ->
            AssistantAlbumImage(
                assistantId = owner,
                conversationId = conversation,
                conversationTitle = conversationTitle,
                nodeId = node,
                messageId = message.id,
                variantIndex = variantIndex,
                createdAt = message.createdAt,
                location = location,
                layout = layout,
            )
        }
    }
}
