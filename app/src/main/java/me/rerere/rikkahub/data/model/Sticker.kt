package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class Sticker(
    val id: String = Uuid.random().toString(),
    val url: String,
    val description: String,
    val enabled: Boolean = true,
    val lastUsedAt: Long = 0L,
    val group: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val emotionTags: List<String> = emptyList(),
)

internal fun normalizeStickerGroupName(name: String?): String? =
    name?.trim()?.takeIf { it.isNotEmpty() }

internal fun normalizeStickerGroups(groups: Iterable<String>): List<String> =
    groups.mapNotNull(::normalizeStickerGroupName).distinct()

internal fun Assistant.canSuggestStickers(library: List<Sticker>): Boolean =
    enableStickers && library.any { it.enabled }
