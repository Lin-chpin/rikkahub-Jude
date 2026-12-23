package me.rerere.rikkahub.ui.pages.setting

import androidx.datastore.preferences.core.preferencesOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.AssistantStickerMigration
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.withLegacyStickerAccess
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.ui.components.ai.filterStickers
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class StickerAssistantSettingsTest {
    @Test fun oldGlobalSwitchMigratesOnceAndNewAssistantsAreOff() = runBlocking {
        val old = listOf(Assistant(name = "A"), Assistant(name = "B"))
        val prefs = preferencesOf(
            SettingsStore.STICKERS_ENABLED to true,
            SettingsStore.ASSISTANTS to JsonInstant.encodeToString(old),
        )
        val migrated = AssistantStickerMigration.migrate(prefs)
        assertFalse(AssistantStickerMigration.shouldMigrate(migrated))
        val current = JsonInstant.decodeFromString<List<Assistant>>(migrated[SettingsStore.ASSISTANTS]!!)
        assertTrue(current.all { it.enableStickers })
        val changed = current.toggleStickerAccess(old.first().id) + Assistant(name = "C")
        assertEquals(listOf(false, true, false), changed.withLegacyStickerAccess(false).map { it.enableStickers })
    }

    @Test fun selectionRoundTripsAndDeletedAssistantsStayDeleted() {
        val first = Assistant(name = "same")
        val second = Assistant(name = "same")
        val selected = listOf(first, second).toggleStickerAccess(second.id)
        val back = JsonInstant.decodeFromString<List<Assistant>>(JsonInstant.encodeToString(selected))
        assertEquals(listOf(first, second.copy(enableStickers = true)), back)
        assertEquals(listOf(first), back.dropLast(1).toggleStickerAccess(second.id))
    }

    @Test fun filtersCombineGroupAndCaseInsensitiveSearch() {
        val a = Sticker(url = "https://img.test/a", description = "Wink", group = "小狗")
        val b = Sticker(url = "https://img.test/b", description = "wink")
        val items = listOf(a, b)
        assertEquals(listOf(a), items.filterStickers("小狗", " wink "))
        assertEquals(listOf(b), items.filterStickers("", ""))
        assertEquals(items, items.filterStickers(null, "WINK"))
        assertEquals(listOf(a), items.filterStickers(null, "小狗"))
    }
}
