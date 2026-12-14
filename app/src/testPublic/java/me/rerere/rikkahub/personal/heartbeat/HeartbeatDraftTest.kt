package me.rerere.rikkahub.personal.heartbeat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatDraftTest {
    private val stored = HeartbeatConfig(enabled = true)
    private val assistantId = "assistant"

    @Test
    fun onlyIdentityIsIgnoredUntilDraftIsSaved() {
        assertFalse(hasUnsavedHeartbeatChanges(stored.copy(assistantId = assistantId), stored, assistantId))
        listOf(
            stored.copy(heartbeatPrompt = "draft"),
            stored.copy(minIntervalMinutes = 30),
            stored.copy(maxIntervalMinutes = 200),
            stored.copy(generationTimeoutSeconds = 40),
            stored.copy(maxToolSteps = 0),
            stored.copy(useAlarmClock = true),
            stored.copy(allowLowRiskWrites = true),
            stored.copy(sentinel = stored.sentinel.copy(minIntervalMinutes = 3)),
            stored.copy(sentinel = stored.sentinel.copy(maxIntervalMinutes = 18)),
            stored.copy(sentinel = stored.sentinel.copy(visionTimeoutSeconds = 90)),
            stored.copy(sentinel = stored.sentinel.copy(generationTimeoutSeconds = 200)),
            stored.copy(sentinel = stored.sentinel.copy(verifiedVisionKey = "model")),
        ).forEach { draft ->
            assertTrue(hasUnsavedHeartbeatChanges(draft, stored, assistantId))
        }
    }

    @Test
    fun outOfRangeInputRemainsDirtyEvenWhenItsNormalizedValueMatchesStorage() {
        val saved = stored.copy(maxToolSteps = 20)
        val draft = saved.copy(maxToolSteps = 21)
        assertTrue(hasUnsavedHeartbeatChanges(draft, saved, assistantId))
        assertFalse(hasUnsavedHeartbeatChanges(draft.normalized(), saved, assistantId))
    }

    @Test
    fun immediateChangesDoNotPersistUnrelatedDraftValues() {
        val sentinel = stored.sentinel.copy(
            enabled = true, guideAccepted = true, verifiedVisionKey = "ready", blockedPackages = setOf("app"),
        )
        val enabled = stored.copy(sentinel = sentinel)
        val written = immediateHeartbeatSettings(stored, enabled, assistantId)
        assertFalse(hasUnsavedHeartbeatChanges(enabled, written, assistantId))

        val edited = enabled.copy(heartbeatPrompt = "draft", maxToolSteps = 2, allowLowRiskWrites = true,
            sentinel = sentinel.copy(visionTimeoutSeconds = 22, blockedPackages = setOf("other")))
        val privacy = immediateHeartbeatSettings(written, edited, assistantId)
        assertEquals(written.copy(sentinel = sentinel.copy(blockedPackages = setOf("other"))), privacy)
        assertTrue(hasUnsavedHeartbeatChanges(edited, privacy, assistantId))
        val disabled = immediateHeartbeatSettings(privacy, edited.copy(enabled = false), assistantId)
        assertFalse(disabled.enabled)
        assertFalse(disabled.sentinel.enabled)
        assertEquals(stored.heartbeatPrompt, disabled.heartbeatPrompt)
    }
}
