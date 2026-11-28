package me.rerere.rikkahub.ui.components.ui

import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Test

class ExtensionSelectorSelectionTest {
    @Test
    fun clickingLorebookFolderAddsAllItemsThenTogglesThemOff() {
        val firstBook = Uuid.random()
        val secondBook = Uuid.random()
        val outsideBook = Uuid.random()
        val folderIds = setOf(firstBook, secondBook)

        val selected = toggleFolderSelectionIds(setOf(firstBook, outsideBook), folderIds)

        assertEquals(setOf(firstBook, secondBook, outsideBook), selected)
        assertEquals(setOf(outsideBook), toggleFolderSelectionIds(selected, folderIds))
    }

    @Test
    fun clickingModeInjectionFolderAddsAllItemsThenTogglesThemOff() {
        val first = Uuid.random()
        val second = Uuid.random()
        val outside = Uuid.random()
        val folderIds = setOf(first, second)

        val selected = toggleFolderSelectionIds(setOf(first, outside), folderIds)

        assertEquals(setOf(first, second, outside), selected)
        assertEquals(setOf(outside), toggleFolderSelectionIds(selected, folderIds))
    }

    @Test
    fun uncheckingSingleModeInjectionKeepsOtherSelections() {
        val first = Uuid.random()
        val second = Uuid.random()

        assertEquals(
            setOf(second),
            updateModeInjectionSelectionIds(setOf(first, second), setOf(first), checked = false),
        )
    }

    @Test
    fun uncheckingSingleBookKeepsOtherSelections() {
        val firstBook = Uuid.random()
        val secondBook = Uuid.random()

        assertEquals(
            setOf(secondBook),
            updateLorebookSelectionIds(setOf(firstBook, secondBook), setOf(firstBook), checked = false),
        )
    }
}
