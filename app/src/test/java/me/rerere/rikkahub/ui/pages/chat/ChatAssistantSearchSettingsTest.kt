package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatAssistantSearchSettingsTest {
    @Test
    fun enablingSearchFromLegacyGlobalOffKeepsOtherAssistantsOff() {
        val currentAssistant = Assistant(id = Uuid.random())
        val otherAssistant = Assistant(id = Uuid.random())
        val settings = Settings(
            enableWebSearch = false,
            assistants = listOf(currentAssistant, otherAssistant),
        )

        val updated = settings.withAssistantWebSearchEnabled(currentAssistant.id, enabled = true)

        assertTrue(updated.enableWebSearch)
        assertTrue(updated.assistants.first { it.id == currentAssistant.id }.webSearchEnabled)
        assertFalse(updated.assistants.first { it.id == otherAssistant.id }.webSearchEnabled)
    }

    @Test
    fun togglingAssistantWhenGlobalGateIsAlreadyOpenPreservesOtherPreferences() {
        val currentAssistant = Assistant(id = Uuid.random(), webSearchEnabled = false)
        val otherAssistant = Assistant(id = Uuid.random(), webSearchEnabled = true)
        val settings = Settings(
            enableWebSearch = true,
            assistants = listOf(currentAssistant, otherAssistant),
        )

        val updated = settings.withAssistantWebSearchEnabled(currentAssistant.id, enabled = true)

        assertTrue(updated.assistants.first { it.id == currentAssistant.id }.webSearchEnabled)
        assertTrue(updated.assistants.first { it.id == otherAssistant.id }.webSearchEnabled)
    }
}
