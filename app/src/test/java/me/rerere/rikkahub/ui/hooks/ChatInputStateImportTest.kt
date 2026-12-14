package me.rerere.rikkahub.ui.hooks

import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatInputStateImportTest {
    @Test
    fun cancelKeepsDraftAndAttachmentsAndEditingOrClearingDropsQuote() {
        val state = ChatInputState()
        val quote = MessageQuote(bodySnapshot = "previous")
        state.setMessageText("draft")
        state.messageContent = listOf(UIMessagePart.Image(url = "file:///photo"))
        val before = state.getContents()
        state.quotedMessage = quote
        state.quotedMessage = null
        assertEquals(before, state.getContents())
        state.quotedMessage = quote
        state.setContents(listOf(UIMessagePart.Text("edit")))
        assertNull(state.quotedMessage)
        state.quotedMessage = quote
        state.clearInput()
        assertNull(state.quotedMessage)
    }

    @Test
    fun pendingFileImportsTrackConcurrentWorkAndNeverGoNegative() {
        val state = ChatInputState()

        state.beginFileImport()
        state.beginFileImport()
        assertEquals(2, state.pendingFileImports)

        state.finishFileImport()
        assertEquals(1, state.pendingFileImports)

        state.finishFileImport()
        state.finishFileImport()
        assertEquals(0, state.pendingFileImports)
    }
}
