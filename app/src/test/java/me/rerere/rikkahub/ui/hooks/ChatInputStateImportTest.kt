package me.rerere.rikkahub.ui.hooks

import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.service.withUserStickers
import me.rerere.rikkahub.ui.components.message.groupMessageParts
import me.rerere.rikkahub.ui.components.message.projectStickers
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatInputStateImportTest {
    @Test
    fun pendingStickersShareDraftWithTextQuoteAndFileWithoutBindingTypedTags() {
        val state = ChatInputState()
        val item = Sticker(url = "https://img.test/a", description = "开心")
        val other = item.copy(id = "second", url = "https://img.test/b")
        state.addSticker(item)
        assertEquals(false, state.isEmpty())
        state.removeSticker(0)
        assertEquals(true, state.isEmpty())
        val quote = MessageQuote(bodySnapshot = "previous")
        val photo = UIMessagePart.Image("file:///photo")
        val text = "今天 [表情:开心]"
        state.setMessageText(text)
        state.quotedMessage = quote
        state.messageContent = listOf(photo)
        state.addSticker(item)
        state.addSticker(other)
        val sent = UIMessage(role = MessageRole.USER, parts = state.getContents(), quote = state.quotedMessage)
            .withUserStickers(state.pendingStickers)
        state.clearInput()
        assertEquals(true, state.isEmpty())
        assertEquals(quote, sent.quote)
        assertEquals(listOf(UIMessagePart.Text(text), photo), sent.parts.take(2))
        val result = projectStickers(sent.parts.groupMessageParts(), sent.annotations)
        assertNull(result[0])
        assertEquals(listOf(item.url, other.url), result.values.flatten().map { it.url })
        state.edit(sent)
        assertEquals(text, state.textContent.text.toString())
        assertEquals(listOf(item.id, other.id), state.pendingStickers.map { it.id })
        assertEquals(listOf(photo), state.messageContent)
    }

    @Test
    fun stickerOnlyMessageCanBeEditedToAddText() {
        val item = Sticker(url = "https://img.test/a", description = "开心")
        val state = ChatInputState()
        state.edit(UIMessage.user("").withUserStickers(listOf(item)))
        state.setMessageText("今天")
        assertEquals(listOf(UIMessagePart.Text("今天")), state.getContents())
        assertEquals(item.id, state.pendingStickers.single().id)
    }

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
