package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContextBySteps
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import org.junit.Assert.assertEquals
import org.junit.Test

class PromptInjectionTransformerTest {
    private val history = List(201) { UIMessage.user("m$it") }

    private fun project(
        messages: List<UIMessage>,
        limit: Int? = null,
        depths: List<Int> = listOf(2, 4),
        continuationTailCount: Int = 0,
    ): List<String> {
        val book = Lorebook(entries = depths.map { depth ->
            PromptInjection.RegexInjection(
                constantActive = true, position = InjectionPosition.AT_DEPTH, injectDepth = depth,
                content = "d$depth", preserveRole = true, role = MessageRole.SYSTEM,
            )
        })
        val assistant = Assistant(
            contextMessageSize = limit ?: 20, contextMessageLimitEnabled = limit != null,
            lorebookIds = setOf(book.id),
        )
        return transformMessages(
            listOf(UIMessage.system("base"), UIMessage.system("summary")) + messages,
            assistant, emptyList(), listOf(book),
            continuationTailCount = continuationTailCount,
        ).map { it.toText() }
    }

    @Test
    fun allDepthsMoveTogetherAndKeepSystemPrefix() {
        for (start in listOf(8, 16, 24, 192)) {
            val prefix = project(history.take(start))
            for (n in start..start + 7) {
                val result = project(history.take(n))
                assertEquals(prefix, result.take(prefix.size))
                assertEquals("m${start - 4}", result[result.indexOf("d4") + 1])
                assertEquals("m${start - 2}", result[result.indexOf("d2") + 1])
            }
        }
        assertEquals(listOf("base", "summary", "d4", "d2", "m0"), project(history.take(1)))
    }

    @Test
    fun beforeFirstStepUsesActualHistoryLength() {
        for (limit in listOf(null, 20)) {
            assertEquals(
                listOf("base", "summary", "d4", "m0", "d2", "m1", "d1", "m2"),
                project(history.take(3), limit, listOf(1, 2, 4)),
            )
        }
        val nine = project(history.take(9), limit = 20)
        assertEquals("m5", nine[nine.indexOf("d4") + 1])
        assertEquals("m7", nine[nine.indexOf("d2") + 1])
    }

    @Test
    fun toolContinuationTailFreezesAtDepthAnchorAcrossStepBoundary() {
        val prefix = history.take(7)
        val tail = listOf("use_skill", "generate_image").map { name ->
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool(name, name, "{}", listOf(UIMessagePart.Text("ok")))))
        }
        val depths = listOf(0, 2, 4)
        val first = project(prefix, depths = depths)
        assertEquals("m5", first[first.indexOf("d2") + 1])
        val continued = project(prefix + tail, depths = depths, continuationTailCount = 2)
        assertEquals(first.dropLast(1) + tail.map { it.toText() } + "d0", continued)
    }

    @Test
    fun limitedWindowsResetTogetherWithoutAnExtraMoveAtTheLimit() {
        for ((limit, ends) in listOf(20 to listOf(10), 40 to listOf(20, 30), 100 to listOf(50, 60, 70, 80, 90))) {
            val stride = limit / 2
            for (n in stride..limit + 2 * stride + 1) {
                val window = history.take(n).limitContextBySteps(limit)
                val expectedSize = if (n <= limit) n else stride + n % stride
                assertEquals("window limit=$limit n=$n", expectedSize, window.size)
                val end = ends.last { it <= expectedSize }
                val result = project(window, limit)
                assertEquals("limit=$limit n=$n", end - 4 + 2, result.indexOf("d4"))
                assertEquals(end - 2 + 3, result.indexOf("d2"))
            }
        }
    }

    @Test
    fun toolPairStaysTogetherAndTavernZeroStaysLast() {
        val tool = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool("id", "search", "{}")))
        val messages = history.take(6) + tool + history[7]
        val result = project(messages, depths = listOf(0, 2))
        assertEquals(listOf("d2", "m5", tool.toText(), "m7", "d0"), result.takeLast(5))
    }
}
