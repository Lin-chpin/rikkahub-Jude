package me.rerere.rikkahub.service

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CompressionTimeMode
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.*
import org.junit.Test

class CompressionTimeSettingsTest {
    @Test fun externallyCreatedConversationsAlsoInheritTheAssistantDefaultOrRequireAChoice() {
        val assistant = Assistant(name = "Role")
        val pending = newExternalConversation(kotlin.uuid.Uuid.random(), assistant)
        assertFalse(pending.compressionTimeModeConfirmed)
        assertEquals(assistant.id, pending.assistantId)
        assertEquals("Role", pending.title)
        val ready = newExternalConversation(kotlin.uuid.Uuid.random(),
            assistant.copy(defaultCompressionTimeMode = CompressionTimeMode.STORY_TIME))
        assertTrue(ready.compressionTimeModeConfirmed)
        assertEquals(CompressionTimeMode.STORY_TIME, ready.compressionTimeMode)
        val restored = Json.decodeFromString<Conversation>(Json.encodeToString(ready))
        assertEquals(ready.id, restored.id)
        assertEquals(ready.assistantId, restored.assistantId)
        assertEquals(CompressionTimeMode.STORY_TIME, restored.compressionTimeMode)
        assertTrue(restored.compressionTimeModeConfirmed)
    }

    @Test fun switchingExistingConversationPreservesSummaryAndRawMessages() {
        val assistant = Assistant()
        val original = Conversation(assistantId = assistant.id, messageNodes = emptyList(),
            compressedSummary = "Old summary with a date", compressedSummaryStateJson = "old state")
        val changed = original.withCompressionTimeMode(CompressionTimeMode.STORY_TIME)
        assertEquals(original.compressedSummary, changed.compressedSummary)
        assertEquals(original.compressedSummaryStateJson, changed.compressedSummaryStateJson)
        assertSame(original.messageNodes, changed.messageNodes)
        assertEquals(CompressionTimeMode.STORY_TIME, changed.compressionTimeMode)
        assertTrue(changed.compressionTimeModeConfirmed)
    }

    @Test fun reminderFollowsEachConversationWithoutChangingSharedAssistant() {
        val assistant = Assistant(enableTimeReminder = false)
        assertTrue(assistant.withConversationTimeMode(CompressionTimeMode.REAL_TIME).enableTimeReminder)
        assertFalse(assistant.withConversationTimeMode(CompressionTimeMode.STORY_TIME).enableTimeReminder)
        assertFalse(assistant.enableTimeReminder)
        val real = Settings(assistants = listOf(assistant)).withAssistantCompressionTimeDefault(assistant.id, CompressionTimeMode.REAL_TIME)
        assertTrue(real.assistants.single().enableTimeReminder)
        val oldStory = Conversation(assistantId = assistant.id, messageNodes = emptyList(), compressionTimeMode = CompressionTimeMode.STORY_TIME)
        assertFalse(real.assistants.single().withConversationTimeMode(oldStory.compressionTimeMode).enableTimeReminder)
    }

    @Test fun firstChoiceIsRequiredOnceAndNewConversationsInheritAssistantDefault() {
        val assistant = Assistant()
        val old = Conversation(assistantId = assistant.id, messageNodes = emptyList())
        assertTrue(old.compressionTimeModeConfirmed)
        assertEquals(CompressionTimeMode.REAL_TIME, old.compressionTimeMode)
        val fresh = old.withInitialCompressionTimeMode(assistant)
        assertFalse(fresh.compressionTimeModeConfirmed)
        val settings = Settings(assistants = listOf(assistant, Assistant()))
        val changed = settings.withAssistantCompressionTimeDefault(assistant.id, CompressionTimeMode.STORY_TIME)
        val savedAssistant = changed.assistants.first()
        assertEquals(null, changed.assistants.last().defaultCompressionTimeMode)
        val next = old.withInitialCompressionTimeMode(savedAssistant)
        assertEquals(CompressionTimeMode.STORY_TIME, next.compressionTimeMode)
        assertTrue(next.compressionTimeModeConfirmed)
        assertEquals(CompressionTimeMode.REAL_TIME, old.compressionTimeMode)
        val restarted = Json.decodeFromString<Assistant>(Json.encodeToString(savedAssistant))
        assertEquals(CompressionTimeMode.STORY_TIME, old.withInitialCompressionTimeMode(restarted).compressionTimeMode)
    }

    @Test fun uncheckingMatchingDefaultClearsItWhileSwitchingOtherModePreservesIt() {
        val assistant = Assistant(defaultCompressionTimeMode = CompressionTimeMode.STORY_TIME, enableTimeReminder = false)
        val settings = Settings(assistants = listOf(assistant))
        // Saving REAL_TIME without remember keeps the assistant's STORY_TIME default intact.
        val kept = settings.updateAssistantCompressionTimeDefault(assistant.id, CompressionTimeMode.REAL_TIME, false)
        assertEquals(CompressionTimeMode.STORY_TIME, kept.assistants.single().defaultCompressionTimeMode)
        // Unchecking STORY_TIME when STORY_TIME is already the assistant default clears it to null.
        val cleared = settings.updateAssistantCompressionTimeDefault(assistant.id, CompressionTimeMode.STORY_TIME, false)
        assertNull(cleared.assistants.single().defaultCompressionTimeMode)
        // Checking remember sets the new default and syncs enableTimeReminder.
        val updated = cleared.updateAssistantCompressionTimeDefault(assistant.id, CompressionTimeMode.REAL_TIME, true)
        assertEquals(CompressionTimeMode.REAL_TIME, updated.assistants.single().defaultCompressionTimeMode)
        assertTrue(updated.assistants.single().enableTimeReminder)
    }
}
