package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.PersistedConversationNodes
import me.rerere.rikkahub.data.repository.afterVisibleChanges
import me.rerere.rikkahub.data.repository.sameStoredMetadata
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationPersistenceTest {
    private val visible = List(181) { UIMessage.user("message $it").toMessageNode() }
    private val archive = List(6231) { Uuid.random() }
    private val current = Conversation(
        assistantId = Uuid.random(), messageNodes = visible,
        compressedSummary = "summary", compressedMessageNodeIds = archive.toSet(),
        hasUnloadedCompressedNodes = true, unloadedCompressedNodeCount = archive.size,
        storedNodeOrder = archive + visible.map { it.id }, unloadedTailPosition = visible.size,
    )
    private val baseline = PersistedConversationNodes(visible, Any(), (6231..6411).toList(), metadata = current)

    @Test fun editSelectAndDeleteVariantsDoNotLoadArchivedRows() = runBlocking {
        var fullLoads = 0
        val original = visible[42]
        val id = current.prepareMutation({ it.messages.any { msg -> msg.id == original.currentMessage.id } }) { fullLoads++ }
        assertEquals(original.id, id)
        val variant = UIMessage.user("edited")
        val edit = current.copy(messageNodes = visible.map {
            if (it.id == id) it.copy(messages = it.messages + variant, selectIndex = 1) else it
        })
        val edited = baseline.afterVisibleChanges(edit, null)
        assertEquals(id, edit.prepareMutation({ it.id == id }) { fullLoads++ })
        val restored = checkNotNull(edit.deleteMessageFromNode(variant.id))
        val saved = edited.afterVisibleChanges(restored, null)
        assertEquals(0, fullLoads)
        assertTrue(restored.hasUnloadedCompressedNodes)
        assertEquals(visible, saved.nodes)
        assertEquals(baseline.visibleIndices, saved.visibleIndices)
        assertTrue(edit.sameStoredMetadata(current))
        assertTrue(current.copy(chatSuggestions = listOf("reply")).sameStoredMetadata(current))
        assertFalse(current.copy(compressedSummary = "changed").sameStoredMetadata(current))
        assertFalse(current.copy(compressedMessageNodeIds = emptySet()).sameStoredMetadata(current))
    }

    @Test fun deletionPreservesPhysicalSlotsAndAppendsAfterOldTail() = runBlocking {
        var fullLoads = 0
        val target = visible[10]
        val id = checkNotNull(current.prepareMutation({ it.id == target.id }) { fullLoads++ })
        val next = checkNotNull(current.deleteMessageFromNode(target.currentMessage.id)).afterVisibleDeletion(current, id)
        val saved = baseline.afterVisibleChanges(next, id)
        assertEquals(0, fullLoads)
        assertTrue(next.hasUnloadedCompressedNodes)
        assertEquals(current.storedNodeOrder - id, next.storedNodeOrder)
        assertEquals(visible - target, saved.nodes)
        assertEquals((6231..6411).toList() - 6241, saved.visibleIndices)
        val appended = next.copy(messageNodes = next.messageNodes + UIMessage.assistant("after").toMessageNode())
        assertEquals(6412, saved.afterVisibleChanges(appended, null).visibleIndices!!.last())
        assertThrows(IllegalStateException::class.java) { baseline.afterVisibleChanges(next, null) }
        Unit
    }

    @Test fun interleavedReplyOffsetsFollowTheDeletedVisibleNode() = runBlocking {
        val mixed = current.copy(
            unloadedGapsBefore = setOf(visible[4].id),
            unloadedReplyPositions = listOf(4 to "earlier", 5 to "later"),
        )
        val next = checkNotNull(mixed.deleteMessageFromNode(visible[4].currentMessage.id))
            .afterVisibleDeletion(mixed, visible[4].id)
        assertEquals(setOf(visible[5].id), next.unloadedGapsBefore)
        assertEquals(listOf(4 to "earlier", 4 to "later"), next.unloadedReplyPositions)
        assertEquals(180, next.unloadedTailPosition)
        var fullLoads = 0
        assertNull(mixed.prepareMutation({ it.id == archive.first() }) { fullLoads++ })
        assertEquals(1, fullLoads)
    }
}
