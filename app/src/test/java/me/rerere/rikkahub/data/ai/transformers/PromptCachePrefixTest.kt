package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import org.junit.Assert.assertEquals
import org.junit.Test

class PromptCachePrefixTest {
    private val entry = PromptInjection.RegexInjection(
        position = InjectionPosition.AT_DEPTH, injectDepth = 2, keywords = listOf("trigger"),
        scanDepth = 1, content = "dynamic", preserveRole = true, role = MessageRole.SYSTEM,
    )
    private val book = Lorebook(entries = listOf(entry, entry.copy(
        constantActive = true, content = "fixed",
    )))
    private val history = listOf(UIMessage.system("base")) + List(22) { UIMessage.user("m$it") }

    private fun request(tail: String, continuation: Int = 0) = transformMessages(
        history + UIMessage.user(tail) + List(continuation) { UIMessage.assistant("step") },
        Assistant(lorebookIds = setOf(book.id)), emptyList(), listOf(book),
        continuationTailCount = continuation,
    ).map { it.toText() }

    @Test fun switchingKeywordKeepsTheHistoryThroughTheConfiguredDepth() {
        val off = request("quiet")
        val on = request("trigger")
        assertEquals("m14", on[on.indexOf("fixed") + 1])
        assertEquals("m21", on[on.indexOf("dynamic") + 1])
        assertEquals(off.takeWhile { it != "m21" }, on.takeWhile { it != "dynamic" })
    }

    @Test fun crossingBucketDuringToolContinuationDoesNotMoveTheFixedEntry() {
        val first = request("quiet")
        assertEquals(first, request("quiet", 2).take(first.size))
    }
}
