package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.ui.hooks.ChatInputState
import kotlin.uuid.Uuid

internal data class ChatDraft(
    val text: String,
    val attachments: List<UIMessagePart>,
    val stickers: List<Sticker>,
    val quote: MessageQuote?,
) {
    fun restore(input: ChatInputState) {
        input.setMessageText(text)
        input.messageContent = attachments
        stickers.forEach(input::addSticker)
        input.quotedMessage = quote
    }
}

internal fun ChatInputState.snapshotDraft(): ChatDraft? {
    // 历史附件归消息所有，不能恢复成可删除的临时附件。
    if (isEditing()) return null
    val text = textContent.text.toString()
    if (text.isEmpty() && messageContent.isEmpty() && pendingStickers.isEmpty() && quotedMessage == null) return null
    return ChatDraft(text, messageContent.toList(), pendingStickers.toList(), quotedMessage)
}

internal fun ChatInputState.submitDraft(send: (ChatDraft) -> Unit) {
    val draft = snapshotDraft() ?: return
    if (isEmpty() || pendingFileImports != 0) return
    send(draft)
    clearInput()
}

// 仅在主线程访问。导航动画期间同一会话的两个 VM 共用输入，最后一个离开时只保留数据。
internal class ChatDraftStore {
    private class Active(val input: ChatInputState, var owners: Int = 1)
    private val active = mutableMapOf<Uuid, Active>()
    private val saved = mutableMapOf<Uuid, ChatDraft>()

    fun acquire(id: Uuid): ChatInputState {
        active[id]?.let {
            it.owners++
            return it.input
        }
        val input = ChatInputState()
        saved.remove(id)?.restore(input)
        active[id] = Active(input)
        return input
    }

    fun release(id: Uuid) {
        val entry = active[id] ?: return
        if (--entry.owners > 0) return
        active.remove(id)
        entry.input.snapshotDraft()?.let { saved[id] = it }
    }

    fun restoreRejected(id: Uuid, draft: ChatDraft) {
        val input = active[id]?.input
        if (input == null) {
            saved.putIfAbsent(id, draft)
        } else if (!input.isEditing() && input.pendingFileImports == 0 && input.snapshotDraft() == null) {
            draft.restore(input)
        }
    }
}
