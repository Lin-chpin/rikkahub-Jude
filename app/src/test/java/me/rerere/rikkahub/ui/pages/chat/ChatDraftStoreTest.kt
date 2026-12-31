package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Sticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

class ChatDraftStoreTest {
    private val store = ChatDraftStore()
    private val id = Uuid.random()
    private val photo = UIMessagePart.Image("file:///photo")
    private val sticker = Sticker(url = "https://img.test/a", description = "开心")
    private val quote = MessageQuote(bodySnapshot = "previous")

    @Test
    fun windowSwitchPreservesMixedDraftAndSuccessfulSubmissionClearsIt() {
        val first = store.acquire(id)
        first.setMessageText("  draft\n")
        first.addSticker(sticker)
        first.messageContent = listOf(photo)
        first.quotedMessage = quote
        store.release(id)
        assertNull(store.acquire(Uuid.random()).snapshotDraft())
        val restored = store.acquire(id)
        val expected = ChatDraft("  draft\n", listOf(photo), listOf(sticker), quote)
        assertEquals(expected, restored.snapshotDraft())
        restored.submitDraft { assertEquals(expected, it) }
        store.release(id)
        assertNull(store.acquire(id).snapshotDraft())
    }

    @Test
    fun overlappingOwnersCannotResurrectOldInput() {
        val old = store.acquire(id)
        old.setMessageText("before")
        val current = store.acquire(id)
        assertSame(old, current)
        current.setMessageText("after")
        store.release(id)
        store.release(id)
        old.setMessageText("late")
        assertEquals("after", store.acquire(id).textContent.text.toString())
    }

    @Test
    fun rejectionAfterDisposalRestoresOnlyWhenNoNewDraftExists() {
        val input = store.acquire(id)
        input.addSticker(sticker)
        lateinit var pending: ChatDraft
        input.submitDraft { pending = it }
        store.release(id)
        store.restoreRejected(id, pending)
        val current = store.acquire(id)
        assertEquals(listOf(sticker), current.pendingStickers)
        current.clearInput()
        current.beginFileImport()
        store.restoreRejected(id, pending)
        assertNull(current.snapshotDraft())
        current.finishFileImport()
        current.quotedMessage = quote
        current.submitDraft { error("quote alone must not be sent") }
        store.restoreRejected(id, pending)
        store.release(id)
        store.restoreRejected(id, pending)
        assertEquals(ChatDraft("", emptyList(), emptyList(), quote), store.acquire(id).snapshotDraft())
    }

    @Test
    fun historyFilesNeverBecomeRemovableDraftFiles() {
        val input = store.acquire(id)
        input.edit(UIMessage.user("original").copy(parts = listOf(photo)))
        assertFalse(input.shouldDeleteFileOnRemove(photo))
        assertNull(input.snapshotDraft())
        input.exitEditingMode()
        assertEquals(emptyList<UIMessagePart>(), input.messageContent)
        input.edit(UIMessage.user("original").copy(parts = listOf(photo)))
        store.release(id)
        assertNull(store.acquire(id).snapshotDraft())
    }

    @Test
    fun sharedTextKeepsRestoredInputAndPendingImportsBlockSubmission() {
        val input = store.acquire(id)
        input.setMessageText("draft")
        input.appendSharedText("shared")
        input.beginFileImport()
        input.submitDraft { error("import still running") }
        assertEquals("draft\nshared", input.textContent.text.toString())
    }
}
