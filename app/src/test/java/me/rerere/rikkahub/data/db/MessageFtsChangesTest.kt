package me.rerere.rikkahub.data.db

import me.rerere.rikkahub.data.db.fts.MessageFtsChanges
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageFtsChangesTest {
    @Test
    fun changesToPreviouslyIndexedNodesWinWhenPendingWritesAreMerged() {
        val add = MessageFtsChanges(added = setOf("new", "deletedBeforeIndexing"))
        val edit = MessageFtsChanges(added = setOf("another"), touched = setOf("old", "deletedBeforeIndexing"))

        val merged = add.merge(edit)
        assertEquals(setOf("new", "another"), merged.added)
        assertEquals(setOf("old", "deletedBeforeIndexing"), merged.touched)
    }

    @Test
    fun broadEditsRebuildOnlyWhenTheyWouldRequireMultipleDeletes() {
        assertFalse(MessageFtsChanges(touched = ids(500)).replaceConversation(500))
        assertFalse(MessageFtsChanges(touched = ids(501)).replaceConversation(2_276))
        assertTrue(MessageFtsChanges(touched = ids(1_138)).replaceConversation(2_276))
        assertFalse(MessageFtsChanges(added = ids(2_276)).replaceConversation(2_276))
    }

    private fun ids(size: Int) = (0 until size).mapTo(mutableSetOf(), Int::toString)
}
