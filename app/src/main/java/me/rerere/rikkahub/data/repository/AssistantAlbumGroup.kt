package me.rerere.rikkahub.data.repository

import kotlinx.datetime.LocalDateTime
import me.rerere.rikkahub.data.db.dao.AssistantAlbumMessageRow
import kotlin.uuid.Uuid

data class AssistantAlbumGroup(
    val assistantId: Uuid,
    val images: List<AssistantAlbumImage>,
    val latestCreatedAt: LocalDateTime,
)

internal fun projectAssistantAlbumGroups(rows: List<AssistantAlbumMessageRow>): List<AssistantAlbumGroup> =
    projectAssistantAlbum(rows)
        .groupBy(AssistantAlbumImage::assistantId)
        .map { (assistantId, images) ->
            AssistantAlbumGroup(assistantId, images, images.first().createdAt)
        }
        .sortedWith(compareByDescending<AssistantAlbumGroup> { it.latestCreatedAt }.thenBy { it.assistantId })
