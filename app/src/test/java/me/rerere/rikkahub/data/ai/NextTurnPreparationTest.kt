package me.rerere.rikkahub.data.ai

import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.runtime.McpMeta
import me.rerere.rikkahub.data.ai.tools.runtime.ToolMenuKey
import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.*
import org.junit.Test

class NextTurnPreparationTest {
    @Test fun preparingLongHistoryPreservesEditsBranchChangesAndNewAttachments() {
        val cache = NextTurnPreparation()
        val conversation = Uuid.random()
        val history = List(1200) { UIMessage.assistant("reply $it") }
        cache.warm(conversation, history)
        val edited = history.last().copy(parts = listOf(UIMessagePart.Text("edited")))
        val tail = UIMessage.user("next").copy(parts = listOf(UIMessagePart.Image("file:///upload/current.jpg")))
        val next = history.dropLast(1) + edited + tail
        for (id in listOf(conversation, Uuid.random())) {
            val prepared = cache.history(id, next)
            assertEquals(next.map { it.forRequestHistory() }, prepared)
            assertSame(edited, prepared[history.lastIndex])
            assertSame(tail, prepared.last())
        }
        val changed = next.takeLast(2)
        cache.warm(conversation, changed)
        assertEquals(changed, cache.history(conversation, changed))
    }

    @Test fun editingMemoryOrChangingToolMetadataInvalidatesOnlyTheAffectedPrompt() {
        val cache = NextTurnPreparation()
        val memories = mutableListOf(AssistantMemory(1, "before"))
        val first = cache.memoryPrompt(memories)
        assertSame(first, cache.memoryPrompt(memories.toList()))
        memories[0] = AssistantMemory(1, "after")
        assertEquals(buildMemoryPrompt(memories), cache.memoryPrompt(memories))
        assertFalse(cache.memoryPrompt(memories).contains("before"))
        val meta = McpMeta("one", "Demo", "demo", "get", "guide", false)
        val entry = ToolMenuKey.Entry(meta, "old", "{}")
        val key = ToolMenuKey(true, listOf(entry))
        assertEquals("first", cache.toolPrompt(key) { "first" })
        assertEquals("first", cache.toolPrompt(key.copy()) { error("unexpected rebuild") })
        val changed = entry.copy(schema = """{"properties":{"x":{}}}""")
        assertEquals("new", cache.toolPrompt(key.copy(entries = listOf(changed))) { "new" })
        assertEquals("empty", cache.toolPrompt(key.copy(entries = emptyList())) { "empty" })
    }
}
