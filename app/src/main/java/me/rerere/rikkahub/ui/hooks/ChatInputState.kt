package me.rerere.rikkahub.ui.hooks

import android.net.Uri
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.model.Sticker

class ChatInputState {
    val textContent = TextFieldState()
    private val widgetDraft = WidgetDraft()

    fun observeWidgetDraft(text: String) = widgetDraft.observe(text)

    fun fillWidgetDraft(prompt: String): Boolean {
        // Exiting an edit would turn attachments owned by history into disposable draft files.
        if (isEditing()) return false
        val text = widgetDraft.fill(textContent.text.toString(), prompt)
        textContent.setTextAndPlaceCursorAtEnd(text)
        return true
    }

    var messageContent by mutableStateOf(listOf<UIMessagePart>())
    var pendingFileImports by mutableIntStateOf(0)
        private set
    var quotedMessage by mutableStateOf<MessageQuote?>(null)
    internal var reattachRequest by mutableStateOf<ImageReattachment?>(null)
    var editingMessage by mutableStateOf<Uuid?>(null)
        private set
    private var editingRole by mutableStateOf<MessageRole?>(null)
    private var editingParts: List<UIMessagePart>? = null
    private var editingAttachmentUrls: Set<String> = emptySet()

    var pendingStickers by mutableStateOf(emptyList<Sticker>())
        private set

    fun addSticker(sticker: Sticker) {
        pendingStickers = pendingStickers + sticker
    }

    fun removeSticker(index: Int) {
        if (index in pendingStickers.indices) {
            pendingStickers = pendingStickers.toMutableList().apply { removeAt(index) }
        }
    }

    fun beginFileImport() {
        pendingFileImports++
    }

    fun finishFileImport() {
        pendingFileImports = (pendingFileImports - 1).coerceAtLeast(0)
    }

    fun clearInput() {
        widgetDraft.reset()
        reattachRequest = null
        pendingStickers = emptyList()
        quotedMessage = null
        textContent.setTextAndPlaceCursorAtEnd("")
        messageContent = emptyList()
        editingMessage = null
        editingRole = null
        editingParts = null
        editingAttachmentUrls = emptySet()
    }

    fun isEditing() = editingMessage != null

    internal fun allowsStickerSelection() = !isEditing() || editingRole == MessageRole.USER

    fun exitEditingMode() {
        if (isEditing()) {
            pendingStickers = emptyList()
            messageContent = messageContent.filterNot { it.attachmentUrlOrNull() in editingAttachmentUrls }
        }
        editingMessage = null
        editingRole = null
        editingParts = null
        editingAttachmentUrls = emptySet()
    }

    fun setMessageText(text: String) {
        widgetDraft.reset()
        textContent.setTextAndPlaceCursorAtEnd(text)
    }

    internal fun appendSharedText(text: String) {
        if (isEditing()) return
        val previous = textContent.text.toString()
        setMessageText(if (previous.isEmpty() || previous.endsWith('\n')) previous + text else "$previous\n$text")
    }

    fun appendText(content: String) {
        textContent.setTextAndPlaceCursorAtEnd(textContent.text.toString() + content)
    }

    fun edit(message: UIMessage) {
        editingMessage = message.id
        editingRole = message.role
        val bindings = message.annotations.filterIsInstance<UIMessageAnnotation.Sticker>().sortedBy { it.ordinal }
        // 手动添加的表情各占末尾一个文本块，不能把用户手写的同名标签也移到附件栏。
        if (message.role == MessageRole.USER && bindings.isNotEmpty() &&
            message.parts.takeLast(bindings.size) == bindings.map { UIMessagePart.Text(it.label) }
        ) {
            setContents(message.parts.dropLast(bindings.size))
            pendingStickers = bindings.map {
                Sticker(id = it.stickerId, url = it.url, description = it.label.substringAfter(':').dropLast(1))
            }
        } else {
            setContents(message.parts)
        }
    }

    fun setContents(contents: List<UIMessagePart>) {
        widgetDraft.reset()
        reattachRequest = null
        pendingStickers = emptyList()
        quotedMessage = null
        val lastTextIndex = contents.indexOfLast { it is UIMessagePart.Text }
        val text = if (lastTextIndex >= 0) {
            (contents[lastTextIndex] as UIMessagePart.Text).text
        } else {
            ""
        }
        textContent.setTextAndPlaceCursorAtEnd(text)
        messageContent = contents.filter { it !is UIMessagePart.Text }
        editingParts = contents
        editingAttachmentUrls = contents.mapNotNull { it.attachmentUrlOrNull() }.toSet()
    }

    fun getContents(): List<UIMessagePart> {
        val text = textContent.text.toString()
        if (isEditing()) {
            val originalParts = editingParts
            if (originalParts != null) {
                val editedTextIndex = originalParts.indexOfLast { it is UIMessagePart.Text }
                val remainingAttachments = messageContent.toMutableList()
                val merged = mutableListOf<UIMessagePart>()

                originalParts.forEachIndexed { index, part ->
                    when {
                        index == editedTextIndex -> {
                            merged.add(UIMessagePart.Text(text))
                        }

                        part is UIMessagePart.Text -> {
                            merged.add(part)
                        }

                        else -> {
                            val currentIndex = remainingAttachments.indexOf(part)
                            if (currentIndex >= 0) {
                                merged.add(remainingAttachments.removeAt(currentIndex))
                            }
                        }
                    }
                }
                if (editedTextIndex < 0 && text.isNotBlank()) merged.add(0, UIMessagePart.Text(text))
                // Newly added attachments are appended in insertion order.
                merged.addAll(remainingAttachments)
                return merged
            }
            return if (text.isBlank()) messageContent else listOf(UIMessagePart.Text(text)) + messageContent
        }
        return if (text.isBlank() && messageContent.isNotEmpty()) messageContent
        else listOf(UIMessagePart.Text(text)) + messageContent
    }

    fun isEmpty(): Boolean {
        return quotedMessage?.image == null && pendingStickers.isEmpty() && getContents().isEmptyInputMessage()
    }

    internal fun chooseChatImage(quote: MessageQuote, question: String = "") {
        if (isEditing() || quote.image == null) return
        quotedMessage = quote.copy(image = quote.image?.copy(reviewed = false), excerpt = null)
        if (question.isNotBlank() && textContent.text.isBlank()) setMessageText(question)
    }

    internal fun finishReattachment(request: ImageReattachment) {
        if (isEditing()) return
        if (quotedMessage == request.quote) quotedMessage = null
        if (textContent.text.isBlank() && request.question.isNotBlank()) setMessageText(request.question)
    }

    fun addImages(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Image(uri.toString()))
        }
        messageContent = newMessage
    }

    fun addVideos(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Video(uri.toString()))
        }
        messageContent = newMessage
    }

    fun addAudios(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Audio(uri.toString()))
        }
        messageContent = newMessage
    }

    fun addFiles(uris: List<UIMessagePart.Document>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach {
            newMessage.add(it)
        }
        messageContent = newMessage
    }

    /**
     * 仅删除当前输入组件临时新增的本地文件。
     * 编辑历史消息时，原有附件不在这里删除，由会话层统一做差异清理。
     */
    fun shouldDeleteFileOnRemove(part: UIMessagePart): Boolean {
        val url = part.attachmentUrlOrNull() ?: return false
        if (!url.startsWith("file:")) return false
        return !isEditing() || url !in editingAttachmentUrls
    }

    private fun UIMessagePart.attachmentUrlOrNull(): String? {
        return when (this) {
            is UIMessagePart.Image -> this.url
            is UIMessagePart.Video -> this.url
            is UIMessagePart.Audio -> this.url
            is UIMessagePart.Document -> this.url
            else -> null
        }
    }
}

internal data class ImageReattachment(val quote: MessageQuote, val question: String)

// Track only the inserted range. Once edited, its text belongs to the user.
internal class WidgetDraft {
    private var previous = ""
    private var start = -1
    private var end = -1

    fun reset() {
        previous = ""
        start = -1
        end = -1
    }

    fun observe(text: String) {
        if (start < 0 || text == previous) return
        val shift = text.length - previous.length
        when {
            text.startsWith(previous.substring(0, end)) -> Unit
            text.endsWith(previous.substring(start)) -> {
                start += shift
                end += shift
            }
            else -> return reset()
        }
        previous = text
    }

    fun fill(text: String, option: String): String {
        observe(text)
        val base = if (start < 0 && text.isNotEmpty() && !text.endsWith('\n')) "$text\n" else text
        if (start < 0) {
            start = base.length
            end = start
        }
        previous = base.replaceRange(start, end, option)
        end = start + option.length
        return previous
    }
}
