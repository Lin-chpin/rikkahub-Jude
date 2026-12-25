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
    var messageContent by mutableStateOf(listOf<UIMessagePart>())
    var pendingFileImports by mutableIntStateOf(0)
        private set
    var quotedMessage by mutableStateOf<MessageQuote?>(null)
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
        if (isEditing()) pendingStickers = emptyList()
        editingMessage = null
        editingRole = null
        editingParts = null
        editingAttachmentUrls = emptySet()
    }

    fun setMessageText(text: String) {
        textContent.setTextAndPlaceCursorAtEnd(text)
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
        return pendingStickers.isEmpty() && getContents().isEmptyInputMessage()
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
