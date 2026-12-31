package me.rerere.rikkahub.data.ai.tools.runtime

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

// GenerationHandler dispatches each batch serially. A new generation owns a new instance.
internal class ToolReuse(private val nanos: () -> Long = System::nanoTime) {
    private data class Receipt(val id: String, val text: String, val at: Long)
    private data class Read(val target: String, val arguments: JsonObject)
    private val reads = linkedMapOf<Read, Receipt>()
    private val inspections = linkedMapOf<String, Receipt>()

    fun invalidateReads() = reads.clear()

    // A compressed or transformed result cannot serve as a reference in the next request.
    fun retainVisible(messages: List<UIMessage>) {
        if (reads.isEmpty() && inspections.isEmpty()) return
        val visible = messages.flatMap { it.getTools() }.associateBy { it.toolCallId }
        fun missing(receipt: Receipt): Boolean {
            val part = visible[receipt.id]?.output?.singleOrNull() as? UIMessagePart.Text
            return part?.text != receipt.text
        }
        reads.values.removeAll(::missing)
        inspections.values.removeAll(::missing)
    }

    fun inspect(call: UIMessagePart.Tool, text: String): List<UIMessagePart> {
        val previous = inspections[text]
        if (previous != null && previous.id != call.toolCallId) {
            val summary = text.lineSequence().first().take(160)
            val hint = "本轮已返回相同说明，请参照前面的 mcp_inspect 结果。$summary"
            if (hint.length < text.length) return listOf(UIMessagePart.Text(hint))
        }
        if (text.length <= 65536 && inspections.size < 16) {
            inspections[text] = Receipt(call.toolCallId, text, nanos())
        }
        return listOf(UIMessagePart.Text(text))
    }

    suspend fun read(
        call: UIMessagePart.Tool, target: String, args: JsonObject,
        execute: suspend () -> List<UIMessagePart>,
    ): List<UIMessagePart> {
        // JsonObject compares keys structurally, preserving array order and JSON value types.
        val key = Read(target, args)
        val previous = reads[key]
        if (previous != null && previous.id != call.toolCallId && nanos() - previous.at in 0L..30_000_000_000L) {
            val text = if (previous.text.length <= 96) previous.text
                else "本轮已读取相同参数，请复用刚才的结果，无需再次查询。"
            return listOf(UIMessagePart.Text(text))
        }
        reads.remove(key)
        val result = execute()
        currentCoroutineContext().ensureActive()
        val text = (result.singleOrNull() as? UIMessagePart.Text)?.text
        if (text != null && text.isNotBlank() && text.length <= 65536 && reads.size < 16 && call.input.length <= 8192) {
            reads[key] = Receipt(call.toolCallId, text, nanos())
        }
        return result
    }
}
