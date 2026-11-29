package me.rerere.rikkahub.personal.heartbeat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant

class SentinelReadinessNoticeTest {
    @Test
    fun keepsNoticesForDifferentAssistants() {
        val first = notice("assistant-1")
        val second = notice("assistant-2")

        val records = upsertSentinelDisabledNotice(
            upsertSentinelDisabledNotice(emptyList(), first),
            second,
        )

        assertEquals(listOf(first, second), records)
    }

    @Test
    fun replacingAnAssistantNoticeDoesNotDuplicateIt() {
        val first = notice("assistant-1")
        val updated = first.copy(createdAtMillis = 2L)

        assertEquals(listOf(updated), upsertSentinelDisabledNotice(listOf(first), updated))
    }

    @Test
    fun clearingOneAssistantKeepsTheOtherNoticeAvailable() {
        val first = notice("assistant-1")
        val second = notice("assistant-2")

        val remaining = removeSentinelDisabledNotice(listOf(first, second), first.assistantId)

        assertEquals(listOf(second), remaining)
        assertNull(removeSentinelDisabledNotice(remaining, second.assistantId).lastOrNull())
    }

    @Test
    fun dummySettingsCannotRunReadinessChecks() {
        assertFalse(canRunSentinelReadiness(Settings.dummy()))
        assertTrue(canRunSentinelReadiness(Settings()))
    }

    @Test
    fun notificationTargetResolvesToTheAssistantNamedByItsId() {
        val selectedAssistant = Assistant(id = Uuid.random(), name = "Selected")
        val notifiedAssistant = Assistant(id = Uuid.random(), name = "Notified")
        val settings = Settings(
            assistantId = selectedAssistant.id,
            assistants = listOf(selectedAssistant, notifiedAssistant),
        )

        assertEquals(
            notifiedAssistant,
            resolveHeartbeatSettingsAssistant(settings, notifiedAssistant.id.toString()),
        )
    }

    private fun notice(assistantId: String) = SentinelDisabledNoticeRecord(
        assistantId = assistantId,
        assistantName = assistantId,
        missingAccessibility = true,
        missingVision = false,
        createdAtMillis = 1L,
    )
}
