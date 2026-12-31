package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.dao.ConversationOwner
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class UnreadConversationTrackerTest {
    private val a = Uuid.random()
    private val b = Uuid.random()
    private val first = Uuid.random()
    private val second = Uuid.random()
    private val third = Uuid.random()
    private var stored = emptySet<String>()
    private fun row(id: Uuid, owner: Uuid) = ConversationOwner(id.toString(), owner.toString())
    private fun restart() = UnreadConversationTracker(stored) { stored = it }.also { tracker ->
        runBlocking {
            tracker.restoreUnread {
                stored.map { ConversationOwner(it.substringBefore(':'), it.substringAfter(':')) }
            }
        }
    }
    private val tracker = restart()

    @Test
    fun oldBackupDropsMissingConversationEvenWhenAssistantStillExists() = runBlocking {
        tracker.markUnread(first, a)
        tracker.markUnread(second, b)
        val restored = UnreadConversationTracker(stored) { stored = it }
        assertTrue(restored.unreadAssistantIds.value.isEmpty())
        assertTrue(restored.unreadConversationIds.value.isEmpty())
        restored.restoreUnread { ids ->
            assertEquals(setOf(first.toString(), second.toString()), ids.toSet())
            listOf(row(second, b))
        }
        assertEquals(setOf(second), restored.unreadConversationIds.value)
        assertEquals(setOf(b), restored.unreadAssistantIds.value)
        assertEquals(setOf("$second:$b"), stored)
        assertEquals(setOf(b), restart().unreadAssistantIds.value)
    }

    @Test
    fun restoredOwnershipComesFromTheDatabaseAndMissingAssistantsArePruned() = runBlocking {
        tracker.markUnread(first, a)
        tracker.markUnread(second, b)
        val restored = UnreadConversationTracker(stored, { it == b }) { stored = it }
        restored.retainAssistants(setOf(b))
        restored.restoreUnread { listOf(row(first, b), row(second, a)) }
        assertEquals(setOf(first), restored.unreadConversationIds.value)
        assertEquals(setOf(b), restored.unreadAssistantIds.value)
        assertEquals(setOf("$first:$b"), stored)
    }

    @Test
    fun startupQueryCannotUndoAReadMoveDeletionOrNewReply() = runBlocking {
        val fourth = Uuid.random()
        for (id in listOf(first, second, third, fourth)) tracker.markUnread(id, a)
        val restored = UnreadConversationTracker(stored) { stored = it }
        restored.restoreUnread {
            restored.onConversationVisible(first)
            restored.onConversationHidden(first)
            assertEquals(setOf("$second:$a", "$third:$a", "$fourth:$a"), stored)
            restored.move(second, b)
            restored.clear(third)
            restored.markUnread(fourth, a)
            listOf(row(first, a), row(second, a), row(third, a))
        }
        assertEquals(setOf(second, fourth), restored.unreadConversationIds.value)
        assertEquals(setOf(a, b), restored.unreadAssistantIds.value)
        assertEquals(setOf("$second:$b", "$fourth:$a"), stored)
    }

    @Test
    fun largeRestoreKeepsMarksOnQueryFailureAndClearsThemAfterConfirmedAbsence() = runBlocking {
        stored = List(1001) { "${Uuid.random()}:$a" }.toSet()
        val before = stored
        val restored = UnreadConversationTracker(stored) { stored = it }
        var queries = 0
        val result = runCatching {
            restored.restoreUnread {
                check(it.size <= 900)
                if (++queries == 2) error("query failed")
                emptyList()
            }
        }
        assertEquals("query failed", result.exceptionOrNull()?.message)
        assertEquals(before, stored)
        restored.restoreUnread { emptyList() }
        assertTrue(stored.isEmpty())
        restored.restoreUnread { error("no pending marks") }
    }

    @Test
    fun onlyAResumedConversationIsReadAndOldPauseDoesNotHideTheNewOne() {
        assertFalse(tracker.isConversationVisible(first))
        tracker.onConversationVisible(first)
        assertTrue(tracker.isConversationVisible(first))
        assertFalse(tracker.isConversationVisible(second))
        tracker.markUnread(first, a)
        assertTrue(stored.isEmpty())
        tracker.onConversationHidden(first)
        assertFalse(tracker.isConversationVisible(first))
        tracker.markUnread(first, a)
        assertEquals(setOf(first), tracker.unreadConversationIds.value)
        tracker.onConversationVisible(second)
        tracker.onConversationHidden(first)
        assertTrue(tracker.isConversationVisible(second))
        tracker.markUnread(second, a)
        assertEquals(setOf(first), tracker.unreadConversationIds.value)
        tracker.onConversationVisible(first)
        assertTrue(tracker.unreadAssistantIds.value.isEmpty())
        assertTrue(restart().unreadConversationIds.value.isEmpty())
    }

    @Test
    fun newWindowForAnotherAssistantLeavesExistingUnreadUntilViewed() {
        tracker.markUnread(first, a)
        tracker.markUnread(second, a)
        tracker.markUnread(third, b)
        tracker.onConversationVisible(Uuid.random())
        val restored = restart()
        assertEquals(setOf(first, second, third), restored.unreadConversationIds.value)
        assertEquals(setOf(a, b), restored.unreadAssistantIds.value)
        restored.onConversationVisible(first)
        assertEquals(setOf(a, b), restored.unreadAssistantIds.value)
        restored.onConversationVisible(second)
        assertEquals(setOf(b), restored.unreadAssistantIds.value)
        restored.onConversationVisible(third)
        assertTrue(stored.isEmpty())
    }

    @Test
    fun moveAndRemovalUpdateOwnersWithoutCreatingUnread() {
        tracker.move(first, b)
        assertTrue(stored.isEmpty())
        tracker.markUnread(first, a)
        tracker.markUnread(second, b)
        tracker.move(first, b)
        assertEquals(setOf(b), restart().unreadAssistantIds.value)
        tracker.clear(first)
        assertEquals(setOf(second), restart().unreadConversationIds.value)
        tracker.markUnread(third, a)
        tracker.retainAssistants(setOf(a))
        assertEquals(setOf(third), restart().unreadConversationIds.value)
        assertEquals(setOf(a), restart().unreadAssistantIds.value)
    }

    @Test
    fun removedAssistantCannotReceiveLateMarksAndCorruptEntriesDoNotHideOtherOwners() = runBlocking {
        tracker.markUnread(first, a)
        val restored = UnreadConversationTracker(stored + listOf("bad", "$second:bad", "$third"), { it == a }) {
            stored = it
        }
        restored.restoreUnread { ids ->
            assertEquals(listOf(first.toString()), ids)
            listOf(row(first, a))
        }
        restored.markUnread(second, b)
        assertEquals(setOf(first), restored.unreadConversationIds.value)
        restored.move(first, b)
        assertTrue(stored.isEmpty())
    }

    @Test
    fun generationRequiresANewVisibleAssistantReply() {
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("答复")))
        assertTrue(message.isNewChatReply(null, null))
        assertFalse(message.isNewChatReply(message.id, message.parts))
        assertTrue(message.isNewChatReply(message.id, listOf(UIMessagePart.Text("前文"))))
        assertFalse(message.copy(parts = listOf(UIMessagePart.Text("  "))).isNewChatReply(null, null))
        assertFalse(message.copy(parts = emptyList()).isNewChatReply(null, null))
        assertFalse(UIMessage.user("提问").isNewChatReply(null, null))
    }
}
