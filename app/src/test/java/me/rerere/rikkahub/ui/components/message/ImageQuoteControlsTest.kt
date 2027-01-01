package me.rerere.rikkahub.ui.components.message

import androidx.compose.runtime.mutableStateOf
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.chatImageQuotes
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.hooks.ImageReattachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageQuoteControlsTest {
    private val front = UIMessagePart.Image("file:///files/${FileFolders.UPLOAD}/front.png")
    private val next = UIMessagePart.Image("file:///files/${FileFolders.UPLOAD}/next.png")
    private val user = UIMessage(role = MessageRole.USER, parts = listOf(front, next))
    private val source = MessageNode(messages = listOf(user))
    private val chat = Conversation(assistantId = Uuid.random(), messageNodes = listOf(source))

    @Test
    fun longPressQuotesTheCurrentPhotoDirectlyAndReplacesOnlyTheQuote() {
        val input = ChatInputState().apply {
            setMessageText("draft")
            messageContent = listOf(front)
            quotedMessage = MessageQuote(bodySnapshot = "text")
        }
        val session = ImageQuoteSession(
            conversation = chat,
            refresh = 0,
            loadHistory = { error("Long press must not scan history") },
            pendingJump = mutableStateOf(null),
            enabled = true,
            openPreview = { error("Long press must not open the viewer") },
            onSelect = { input.chooseChatImage(it) },
            onContinue = { _, _ -> error("Long press must not send") },
            onReattach = { _, _ -> error("Long press must not open the attachment picker") },
        )
        val actions = PhotoQuoteActions(imageQuoteRow(chat, listOf(source), null, true), session)
        val (first, second) = chat.chatImageQuotes(user.id)
        checkNotNull(actions.quote(next.url)).invoke()
        assertEquals(second, input.quotedMessage)
        checkNotNull(actions.quote(front.url)).invoke()
        assertEquals(first, input.quotedMessage)
        assertEquals("draft", input.textContent.text.toString())
        assertEquals(listOf(front), input.messageContent)
        assertNull(session.pendingJump.value)
        assertNull(actions.quote("unknown"))
    }

    @Test
    fun quoteOnlyDraftCanSendAndSwitchingOrRemovingItPreservesOtherInput() {
        val (first, second) = chat.chatImageQuotes(user.id)
        val input = ChatInputState()
        input.chooseChatImage(first)
        assertFalse(input.isEmpty())
        assertTrue(input.messageContent.isEmpty())
        input.setMessageText("keep my text")
        input.messageContent = listOf(front)
        input.chooseChatImage(second, "original question")
        assertEquals(second, input.quotedMessage)
        input.quotedMessage = null
        assertEquals("keep my text", input.textContent.text.toString())
        assertEquals(listOf(front), input.messageContent)
        input.clearInput()
        assertTrue(input.isEmpty())
    }

    @Test
    fun clickedCandidateUsesTheQuestionBeforeThatReplyAndDropsAssistantReviewStatus() {
        val question = MessageNode(messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Which lake?"))),
        ))
        val reply = MessageNode(messages = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Pick one"))),
        ))
        val later = MessageNode(messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Other topic"))),
        ))
        val history = chat.copy(messageNodes = listOf(source, question, reply, later))
        val choice = history.chatImageQuotes(user.id).last()
        val input = ChatInputState()
        input.chooseChatImage(
            choice.copy(image = choice.image?.copy(reviewed = true), excerpt = "description"),
            history.imageQuestion(reply.id),
        )
        assertEquals("Which lake?", input.textContent.text.toString())
        assertEquals(choice, input.quotedMessage)
        assertEquals("", history.imageQuestion(Uuid.random()))
    }

    @Test
    fun reattachmentOnlyClearsMatchingQuoteAndEditingCannotAdoptADifferentImage() {
        val (first, second) = chat.chatImageQuotes(user.id)
        val input = ChatInputState()
        input.chooseChatImage(first)
        input.finishReattachment(ImageReattachment(first, "Look again"))
        assertNull(input.quotedMessage)
        assertEquals("Look again", input.textContent.text.toString())
        input.chooseChatImage(second)
        input.finishReattachment(ImageReattachment(first, "late result"))
        assertEquals(second, input.quotedMessage)
        assertEquals("Look again", input.textContent.text.toString())
        input.edit(user)
        input.chooseChatImage(second)
        assertNull(input.quotedMessage)
    }

    @Test
    fun groupedToolImageKeepsItsActualOwnerAndHiddenBranchCannotHighlight() {
        val generated = UIMessagePart.Image("file:///files/${FileFolders.IMAGES}/generated.png")
        val tool = UIMessagePart.Tool("gen", "generate_image", "{}", listOf(generated))
        val image = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Done")))
        val generation = MessageNode(messages = listOf(image, reply))
        val text = MessageNode(messages = listOf(reply))
        val history = chat.copy(messageNodes = listOf(source, generation, text))
        val quote = history.chatImageQuotes(image.id).single()
        val row = imageQuoteRow(history, listOf(generation, text), quote, true)
        assertEquals(generated.url, row.highlightedUrl)
        assertEquals(generation.id, row.byUrl.getValue(generated.url).sourceNodeId)
        assertEquals("gen", row.byUrl.getValue(generated.url).image?.toolCallId)
        val switched = generation.copy(selectIndex = 1)
        val changed = history.copy(messageNodes = listOf(source, switched))
        val hidden = imageQuoteRow(changed, listOf(switched), quote, true)
        assertNull(hidden.highlightedUrl)
        assertTrue(hidden.byUrl.isEmpty())
    }
}
