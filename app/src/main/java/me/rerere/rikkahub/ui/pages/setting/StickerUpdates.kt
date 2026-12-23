package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.files.StickerBatch
import me.rerere.rikkahub.data.files.validStickerUrl
import me.rerere.rikkahub.data.model.Sticker

internal fun List<Assistant>.toggleStickerAccess(id: Uuid): List<Assistant> =
    map { if (it.id == id) it.copy(enableStickers = !it.enableStickers) else it }

internal suspend fun SettingsStore.insertStickers(batch: StickerBatch): List<Sticker> {
    var additions = emptyList<Sticker>()
    update { current ->
        additions = batch.newItems(current.stickers)
        current.copy(stickers = current.stickers + additions)
    }
    return additions
}

internal fun List<Sticker>.saveSticker(item: Sticker, adding: Boolean): List<Sticker>? {
    if (!validStickerUrl(item.url) || item.description.isBlank()) return null
    val others = if (adding) this else filterNot { it.id == item.id }
    if (StickerBatch(listOf(item), 0).newItems(others).isEmpty()) return null
    if (adding) return this + item
    if (none { it.id == item.id }) return null
    // 编辑期间可能有聊天命中，保留最新的使用时间。
    return map { if (it.id == item.id) item.copy(lastUsedAt = it.lastUsedAt) else it }
}

internal enum class StickerBatchAction { Enable, Disable, Delete }

internal fun List<Sticker>.applyStickerBatch(ids: Set<String>, action: StickerBatchAction): List<Sticker> {
    if (ids.isEmpty()) return this
    return when (action) {
        StickerBatchAction.Delete -> filterNot { it.id in ids }
        StickerBatchAction.Enable, StickerBatchAction.Disable -> map {
            if (it.id in ids) it.copy(enabled = action == StickerBatchAction.Enable) else it
        }
    }
}
