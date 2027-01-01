package me.rerere.rikkahub.data.ai

import java.lang.ref.WeakReference
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.runtime.ToolMenuKey
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.voice.withoutLeakedVoicePace

internal fun UIMessage.forRequestHistory(): UIMessage {
    val clean = withoutLeakedVoicePace(history = true)
    if (clean.annotations.isEmpty()) return clean
    return clean.copy(annotations = clean.annotations.filterNot {
        it is UIMessageAnnotation.Sticker || it is UIMessageAnnotation.McpTaskReplySource
    })
}

/** One bounded, in-memory hint. A miss or a concurrent reply simply takes the regular path. */
internal class NextTurnPreparation {
    private class PreparedText(source: UIMessage, clean: UIMessage) {
        val original = WeakReference(source)
        val result = WeakReference(clean)
    }

    private data class History(val conversation: Uuid, val entries: Map<Uuid, PreparedText>)
    @Volatile private var history: History? = null
    @Volatile private var memory: Pair<List<AssistantMemory>, String>? = null
    @Volatile private var menu: Pair<ToolMenuKey, String>? = null

    fun history(conversation: Uuid, messages: List<UIMessage>): List<UIMessage> {
        val cached = history?.takeIf { it.conversation == conversation }?.entries
        return messages.map { source ->
            val prior = cached?.get(source.id)
            if (prior != null && prior.original.get() === source) prior.result.get() ?: source.forRequestHistory()
            else source.forRequestHistory()
        }
    }

    fun warm(conversation: Uuid, messages: List<UIMessage>) {
        val previous = history?.takeIf { it.conversation == conversation }?.entries
        val prepared = buildMap {
            for (message in messages.takeLast(4096)) {
                // Never hold file projections, executable tools or hidden captures across requests.
                if (message.role != MessageRole.ASSISTANT || message.parts.any { it !is UIMessagePart.Text }) continue
                val prior = previous?.get(message.id)
                val hit = prior != null && prior.original.get() === message && prior.result.get() != null
                put(message.id, if (hit) checkNotNull(prior) else PreparedText(message, message.forRequestHistory()))
            }
        }
        history = History(conversation, prepared)
    }

    fun memoryPrompt(memories: List<AssistantMemory>): String {
        memory?.takeIf { it.first == memories }?.let { return it.second }
        val prompt = buildMemoryPrompt(memories)
        memory = if (prompt.length <= 128_000) memories.toList() to prompt else null
        return prompt
    }

    fun toolPrompt(key: ToolMenuKey, build: () -> String): String {
        menu?.takeIf { it.first == key }?.let { return it.second }
        val prompt = build()
        menu = if (key.entries.size <= 256 && prompt.length <= 128_000) key to prompt else null
        return prompt
    }
}
