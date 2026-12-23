package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.model.Sticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class StickerBatchManagementTest {
    private val first = Sticker(url = "https://img.test/a", description = "开心", group = "cat", lastUsedAt = 123L)
    private val second = Sticker(url = "https://img.test/b", description = "开心", enabled = false)
    private val other = Sticker(url = "https://img.test/c", description = "开心")
    private val items = listOf(first, second, other)
    private val ids = setOf(first.id, second.id, "removed-id")

    @Test fun changesOnlyAvailabilityOnCurrentCopies() {
        val disabled = items.applyStickerBatch(ids, StickerBatchAction.Disable)
        assertEquals(listOf(first.copy(enabled = false), second, other), disabled)
        assertEquals(listOf(first, second.copy(enabled = true), other),
            disabled.applyStickerBatch(ids, StickerBatchAction.Enable))
    }

    @Test fun deletionIgnoresStaleIdsAndPreservesNewItems() {
        assertEquals(listOf(other), items.applyStickerBatch(ids, StickerBatchAction.Delete))
        assertEquals(emptyList<Sticker>(), items.applyStickerBatch(items.map { it.id }.toSet(), StickerBatchAction.Delete))
    }

    @Test fun emptySelectionIsSafeForEveryAction() {
        StickerBatchAction.entries.forEach { assertSame(items, items.applyStickerBatch(emptySet(), it)) }
    }
}
