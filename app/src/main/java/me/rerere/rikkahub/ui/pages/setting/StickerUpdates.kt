package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.files.StickerBatch
import me.rerere.rikkahub.data.files.validStickerUrl
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.data.model.normalizeStickerGroupName
import me.rerere.rikkahub.data.model.normalizeStickerGroups
import me.rerere.rikkahub.service.validateManualStickerEmotionTags

internal fun List<Assistant>.toggleStickerAccess(id: Uuid): List<Assistant> =
    map { if (it.id == id) it.copy(enableStickers = !it.enableStickers) else it }

internal fun resolvedStickerGroups(stickers: List<Sticker>, savedGroups: List<String>): List<String> =
    normalizeStickerGroups(savedGroups + stickers.mapNotNull(Sticker::group))

internal fun createStickerGroup(savedGroups: List<String>, stickers: List<Sticker>, rawName: String): List<String>? {
    val name = normalizeStickerGroupName(rawName) ?: return null
    val groups = resolvedStickerGroups(stickers, savedGroups)
    return if (name in groups) null else groups + name
}

internal fun renameStickerGroup(
    stickers: List<Sticker>,
    savedGroups: List<String>,
    oldName: String,
    newRawName: String,
): Pair<List<Sticker>, List<String>>? {
    val old = normalizeStickerGroupName(oldName) ?: return null
    val new = normalizeStickerGroupName(newRawName) ?: return null
    val groups = resolvedStickerGroups(stickers, savedGroups)
    if (old !in groups || (new != old && new in groups)) return null
    val moved = stickers.map { sticker ->
        if (normalizeStickerGroupName(sticker.group) == old) sticker.copy(group = new) else sticker
    }
    return moved to groups.map { if (it == old) new else it }
}

internal fun deleteStickerGroup(
    stickers: List<Sticker>,
    savedGroups: List<String>,
    groupName: String,
    deleteStickers: Boolean = false,
): Pair<List<Sticker>, List<String>> {
    val groups = resolvedStickerGroups(stickers, savedGroups)
    val name = normalizeStickerGroupName(groupName) ?: return stickers to groups
    val remaining = stickers.mapNotNull { sticker ->
        when {
            normalizeStickerGroupName(sticker.group) != name -> sticker
            deleteStickers -> null
            else -> sticker.copy(group = null)
        }
    }
    return remaining to (groups - name)
}

internal fun moveStickersToGroup(
    stickers: List<Sticker>,
    savedGroups: List<String>,
    ids: Set<String>,
    targetGroup: String?,
): Pair<List<Sticker>, List<String>> {
    val groups = resolvedStickerGroups(stickers, savedGroups)
    if (stickers.none { it.id in ids }) return stickers to groups
    val target = normalizeStickerGroupName(targetGroup)
    val moved = stickers.map { if (it.id in ids) it.copy(group = target) else it }
    return moved to resolvedStickerGroups(moved, groups)
}

internal fun stickerImportAdditions(
    batch: StickerBatch,
    existing: List<Sticker>,
    targetGroup: String?,
    keepFileGroups: Boolean,
): List<Sticker> {
    val target = normalizeStickerGroupName(targetGroup)
    return batch.newItems(existing).map { sticker ->
        sticker.copy(group = if (keepFileGroups) normalizeStickerGroupName(sticker.group) else target)
    }
}

internal suspend fun SettingsStore.insertStickers(
    batch: StickerBatch,
    targetGroup: String? = null,
    keepFileGroups: Boolean = false,
): List<Sticker> {
    var additions = emptyList<Sticker>()
    update { current ->
        additions = stickerImportAdditions(batch, current.stickers, targetGroup, keepFileGroups)
        if (additions.isEmpty()) return@update current
        val updated = current.stickers + additions
        current.copy(stickers = updated, stickerGroups = resolvedStickerGroups(updated, current.stickerGroups))
    }
    return additions
}

internal fun List<Sticker>.saveSticker(
    item: Sticker,
    adding: Boolean,
    emotionTagsChanged: Boolean = false,
): List<Sticker>? {
    if (!validStickerUrl(item.url) || item.description.isBlank()) return null
    val editedTags = if (adding || emotionTagsChanged) {
        validateManualStickerEmotionTags(item.emotionTags) ?: return null
    } else null
    val others = if (adding) this else filterNot { it.id == item.id }
    if (StickerBatch(listOf(item), 0).newItems(others).isEmpty()) return null
    val updated = item.copy(group = normalizeStickerGroupName(item.group))
    if (adding) return this + updated.copy(emotionTags = editedTags.orEmpty())
    if (none { it.id == item.id }) return null
    return map { current ->
        if (current.id != item.id) current else updated.copy(
            lastUsedAt = current.lastUsedAt,
            enabled = current.enabled,
            emotionTags = editedTags ?: current.emotionTags,
        )
    }
}

internal fun List<Sticker>.deleteSelectedStickers(ids: Set<String>): List<Sticker> =
    if (ids.isEmpty()) this else filterNot { it.id in ids }

internal fun stickerDragSelection(
    ids: List<String>,
    initialSelection: Set<String>,
    anchor: Int,
    end: Int,
): Set<String> {
    if (anchor !in ids.indices || end !in ids.indices) return initialSelection
    // Rebuild from the initial selection so reversing direction restores the cells left behind.
    val range = ids.subList(minOf(anchor, end), maxOf(anchor, end) + 1)
    return if (ids[anchor] in initialSelection) initialSelection - range else initialSelection + range
}
