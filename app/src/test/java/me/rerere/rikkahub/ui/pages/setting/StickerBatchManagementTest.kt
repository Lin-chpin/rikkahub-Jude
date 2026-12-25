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

    @Test fun deletionIgnoresStaleIdsAndPreservesNewItems() {
        assertEquals(listOf(other), items.deleteSelectedStickers(ids))
        assertEquals(emptyList<Sticker>(), items.deleteSelectedStickers(items.map { it.id }.toSet()))
        assertSame(items, items.deleteSelectedStickers(emptySet()))
    }

    @Test fun fastDragSelectsAllBetweenAnchorAndEndInEitherDirection() {
        val visible = listOf("a", "b", "c", "d", "e")
        val initial = setOf("e")
        assertEquals(setOf("a", "b", "c", "d", "e"), stickerDragSelection(visible, initial, 0, 3))
        assertEquals(setOf("b", "c", "d", "e"), stickerDragSelection(visible, initial, 3, 1))
    }

    @Test fun selectedAnchorClearsRangeAndMovingBackRestoresOriginalSelection() {
        val visible = listOf("a", "b", "c", "d", "e")
        val initial = setOf("a", "c", "d", "e")
        assertEquals(setOf("a"), stickerDragSelection(visible, initial, 2, 4))
        assertEquals(setOf("a", "d", "e"), stickerDragSelection(visible, initial, 2, 2))
        assertEquals(initial, stickerDragSelection(visible, initial, 2, 5))
    }
}
