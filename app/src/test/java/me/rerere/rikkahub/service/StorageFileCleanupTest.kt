package me.rerere.rikkahub.service

import kotlinx.serialization.encodeToString
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.favorite.NodeFavoriteAdapter
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class StorageFileCleanupTest {
    @Test
    fun assistantRemovalDeletesOnlyOwnedUnreferencedCapturesWithoutWaitingForGrace() {
        val path = "sentinel_captures/sentinel-123.jpg"
        val owned = AttachmentReferences().apply {
            json("""[{"url":"file:///data/user/0/app/files/$path"}]""", ownedOnly = true)
        }.paths
        assertEquals(setOf(path), owned)
        assertTrue(eligibleAttachment(path, 999, null, 1000, emptySet(), owned, removingAssistant = true))
        assertFalse(eligibleAttachment(path, 999, null, 1000, owned, owned, removingAssistant = true))
        assertFalse(eligibleAttachment(path, 999, null, 1000, emptySet(), emptySet(), removingAssistant = true))
        assertFalse(eligibleAttachment(path, 999, null, 1000, emptySet(), owned))
    }

    @Test
    fun everyBranchNestedAudioAndEncodedPathsRemainProtected() {
        val refs = AttachmentReferences()
        refs.json(
            """[{"parts":[{"output":[{"url":"file:///data/user/0/app/files/upload/a%20b+c.jpg"}]}]},
               {"annotations":[{"audioSegmentsByMessageId":{"key":[{"audioUri":"upload/audio.mp3"}]}},
                {"uri":"file:///app/files/images/call.png"}]}]"""
        )
        refs.add("/data/data/app/no_backup/image_references/reference-1.png")
        assertTrue("upload/a b+c.jpg" in refs.paths)
        assertTrue("upload/audio.mp3" in refs.paths)
        assertTrue("images/call.png" in refs.paths)
        assertTrue("image_references/reference-1.png" in refs.paths)
    }

    @Test
    fun automaticRemovalNeverTreatsPlainMessageTextAsAnOwnedFile() {
        val refs = AttachmentReferences()
        refs.json("""[{"text":"upload/unrelated.png"},{"url":"upload/owned.png"}]""", ownedOnly = true)
        assertEquals(setOf("upload/owned.png"), refs.paths)
    }

    @Test
    fun onlyConfirmedOldAndStillUnreferencedAttachmentsAreEligible() {
        val path = "upload/book.pdf"
        val now = 1_000_000L
        fun allowed(modified: Long, created: Long? = null, kept: Set<String> = emptySet(),
                    candidates: Set<String>? = setOf(path)) =
            eligibleAttachment(path, modified, created, now, kept, candidates)
        assertTrue(allowed(400_000L))
        assertFalse(allowed(400_001L))
        assertFalse(allowed(0))
        assertFalse(allowed(1, 400_001L))
        assertFalse(allowed(1, kept = setOf(path)))
        assertFalse(allowed(1, candidates = emptySet()))
        assertTrue(allowed(1, candidates = null))
    }

    @Test
    fun aFavoriteKeepsItsOriginalBranchesAndAttachmentsAfterArchiving() {
        val messages = listOf(
            UIMessage.user("photo").copy(parts = listOf(UIMessagePart.Image(url = "file:///files/upload/test.jpg"))),
            UIMessage.user("another version"),
        )
        val node = MessageNode(messages = messages, selectIndex = 1)
        val conversation = Uuid.random()
        val favorite = NodeFavoriteAdapter.buildFavoriteEntity(
            NodeFavoriteTarget(conversationId = conversation, conversationTitle = "title", nodeId = node.id, node = node), null, 1L
        )
        assertNull(NodeFavoriteAdapter.archivedNode(favorite))
        val snapshot = NodeFavoriteAdapter.archive(
            MessageNodeEntity(node.id.toString(), conversation.toString(), 0, JsonInstant.encodeToString(messages), 1)
        )
        assertEquals(node, NodeFavoriteAdapter.archivedNode(favorite.copy(snapshotJson = snapshot)))
        val refs = AttachmentReferences()
        refs.json(snapshot)
        assertTrue("upload/test.jpg" in refs.paths)
    }
}
