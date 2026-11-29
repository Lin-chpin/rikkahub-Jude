package me.rerere.rikkahub.personal.heartbeat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatPromptExpansionPreferenceTest {
    @Test
    fun missingPreferenceDefaultsToExpanded() {
        assertTrue(resolveHeartbeatPromptExpanded(savedValue = null))
    }

    @Test
    fun collapsedChoiceIsRestoredFromSavedPreference() {
        assertFalse(resolveHeartbeatPromptExpanded(savedValue = false))
        assertTrue(resolveHeartbeatPromptExpanded(savedValue = true))
    }

    @Test
    fun preferenceKeyIsScopedPerAssistant() {
        assertEquals("prompt_expanded", heartbeatPromptExpandedPreferenceKey(null))
        assertEquals("prompt_expanded_assistant-a", heartbeatPromptExpandedPreferenceKey("assistant-a"))
        assertNotEquals(
            heartbeatPromptExpandedPreferenceKey("assistant-a"),
            heartbeatPromptExpandedPreferenceKey("assistant-b"),
        )
    }
}
