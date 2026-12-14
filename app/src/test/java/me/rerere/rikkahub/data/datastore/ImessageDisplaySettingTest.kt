package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImessageDisplaySettingTest {
    @Test
    fun legacyStyleMigratesOnceAndIndividualChoicesSurviveReload() = runBlocking {
        val original = listOf(Assistant(name = "first"), Assistant(name = "second"))
        val prefs = mutablePreferencesOf(
            SettingsStore.DISPLAY_SETTING to """{"imessageChatStyle":true,"showAssistantBubble":true}""",
            SettingsStore.ASSISTANTS to JsonInstant.encodeToString(original),
        )
        assertTrue(AssistantChatStyleMigration.shouldMigrate(prefs))
        val migrated = AssistantChatStyleMigration.migrate(prefs)
        val display = JsonInstant.decodeFromString<DisplaySetting>(migrated[SettingsStore.DISPLAY_SETTING]!!)
        assertFalse(display.imessageChatStyle)
        assertTrue(display.showAssistantBubble)
        val assistants = JsonInstant.decodeFromString<List<Assistant>>(migrated[SettingsStore.ASSISTANTS]!!)
        assertEquals(original.map { it.copy(imessageChatStyle = true) }, assistants)
        val edited = migrated.toMutablePreferences()
        val choices = listOf(assistants.first().copy(imessageChatStyle = false), assistants.last(), Assistant())
        edited[SettingsStore.ASSISTANTS] = JsonInstant.encodeToString(choices)
        assertFalse(AssistantChatStyleMigration.shouldMigrate(edited))
        assertEquals(listOf(false, true, false),
            JsonInstant.decodeFromString<List<Assistant>>(edited[SettingsStore.ASSISTANTS]!!).map { it.imessageChatStyle })
    }

    @Test
    fun `old display settings without style field keep original appearance`() {
        assertFalse(JsonInstant.decodeFromString<DisplaySetting>("{}").imessageChatStyle)
    }

    @Test
    fun `enabled style survives display settings serialization`() {
        val encoded = JsonInstant.encodeToString(DisplaySetting(imessageChatStyle = true))
        assertTrue(JsonInstant.decodeFromString<DisplaySetting>(encoded).imessageChatStyle)
    }
}
