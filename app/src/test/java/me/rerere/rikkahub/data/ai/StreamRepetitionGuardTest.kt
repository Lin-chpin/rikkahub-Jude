package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamRepetitionGuardTest {
    @Test
    fun detectsFourExactCopiesInTheTail() {
        val guard = StreamRepetitionGuard()
        val id = Uuid.random()
        val block = "Please stop and go back to the beginning of the same scene."
        assertFalse(guard.append(id, normalProse(3_300)))
        assertTrue(guard.append(id, block.repeat(4)))
    }

    @Test
    fun removesRepeatedTextAlreadyPublishedAcrossStreamingChunks() {
        val guard = StreamRepetitionGuard()
        val user = UIMessage.user("Continue")
        val normal = "Here is the earlier answer.\n"
        val repeated = "手机还是没有响，窗外的光线已经暗下来了。"
        val first = guard.applyChunk(listOf(user), chunk(UIMessagePart.Text(normal + repeated.repeat(3))))
        assertFalse(first.stopped)

        val stopped = guard.applyChunk(first.messages, chunk(UIMessagePart.Text(repeated)))

        assertTrue(stopped.stopped)
        assertEquals(user, stopped.messages.first())
        assertEquals(normal + repeated, stopped.messages.last().toText())
    }

    @Test
    fun detectsShortCjkRepeatBeforeMoreTextInTheSameDelta() {
        val guard = StreamRepetitionGuard()
        val user = UIMessage.user("Continue")
        val prefix = "前面的正常回答。"
        val repeated = "电话还没有响。"
        val next = guard.applyChunk(
            listOf(user),
            chunk(UIMessagePart.Text(prefix + repeated.repeat(4) + "多出来的这段不再追加。")),
        )

        assertTrue(next.stopped)
        assertEquals(prefix + repeated, next.messages.last().toText())
    }

    @Test
    fun ignoresToolArgumentsThatContainRepeatedText() {
        val guard = StreamRepetitionGuard()
        val tool = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "write",
            input = """{"text":"${"Repeated data.".repeat(800)}"}""",
        )
        val first = guard.applyChunk(listOf(UIMessage.user("Continue")), chunk(tool))
        val next = guard.applyChunk(first.messages, chunk(UIMessagePart.Text("The tool is ready.")))

        assertFalse(first.stopped)
        assertFalse(next.stopped)
        assertEquals(tool, next.messages.last().getTools().single())
    }

    @Test
    fun detectsHeartbeatTemplateLoopDespiteChangingTimestampsAndPunctuation() {
        val text = (0 until 45).joinToString("\n\n") { index ->
            val time = "12:%02d:%02d".format(index, index + 1)
            val punctuation = if (index % 2 == 0) "。" else "！"
            "北京时间$time$punctuation 我看见时间往前走了一点，手机仍然没有响。桌边的光落在杯口，我想着等会儿也许你会回来。".repeat(2)
        }
        assertTrue(text.length >= 4_000)
        assertTrue(trips(text))
    }

    @Test
    fun cutsConsecutiveTimestampLinesAndLeavesTheFirstOne() {
        val guard = StreamRepetitionGuard()
        val user = UIMessage.user("Continue")
        val prefix = "前面的正常回答。\n"
        val lines = (1..12).map { index ->
            "北京时间12:${index.toString().padStart(2, '0')} 我看见时间往前走了一点，手机仍然没有响。\n"
        }
        val update = guard.applyChunk(listOf(user), chunk(UIMessagePart.Text(prefix + lines.joinToString(""))))

        assertTrue(update.stopped)
        assertEquals(prefix + lines.first(), update.messages.last().toText())
        assertFalse(trips("~~~text\n" + lines.joinToString("") + "~~~\n"))
    }

    @Test
    fun detectsCjkClockDateAndDurationVariantsInRepeatedParagraphs() {
        val digits = "零一二三四五六七八九"
        fun numeral(value: Int) = "${digits[value / 10]}${digits[value % 10]}"
        val prose = "手机仍然安静地躺在桌面，窗外的光从杯口悄悄滑过。我把手中的书放下，听着风轻轻擦过窗沿，又回头看了一眼没有消息的对话框。"
        val text = (0 until 48).joinToString("\n\n") { index ->
            "十二月${numeral(index % 30 + 1)}日，九点${numeral(index)}分，已经等了${numeral(index + 10)}分钟，第${numeral(index + 1)}次看看。" +
                prose.repeat(2)
        }
        assertTrue(text.length >= 4_000)
        assertTrue(trips(text))
    }

    @Test
    fun doesNotStripCjkNumberCharactersUsedAsNamesOrAdverbs() {
        val names = "零一二三四五六七八九"
        val prose = "十分开心地将书放回书架，走向巷口，看见晚风把树叶轻轻向上推起。这时灯光从石板上漫过去，街边一人朝这边走来。"
        val text = (0 until 48).joinToString("\n\n") { index ->
            "小${names[index / 10]}${names[index % 10]}在窗边点头，然后" + prose.repeat(2)
        }
        assertTrue(text.length >= 4_000)
        assertFalse(trips(text))
    }

    @Test
    fun leavesLongNarrativeAndTechnicalProseAlone() {
        assertFalse(trips(normalProse(10_300)))
        val names = ('a'..'z').toList()
        val technical = (0 until 100).joinToString("\n\n") { index ->
            val key = "${names[index / 26]}${names[index % 26]}"
            "The $key method maps a buffered response into a queued event. Its contract covers retries, " +
                "and `stream$key` owns the callback registered for the next request."
        }
        assertTrue(technical.length >= 10_000)
        assertFalse(trips(technical))
    }

    @Test
    fun splitFenceDelimitersExcludeRepeatedCode() {
        val guard = StreamRepetitionGuard()
        val id = Uuid.random()
        val fence = "```"
        assertFalse(guard.append(id, fence.take(1)))
        assertFalse(guard.append(id, fence.drop(1) + "kotlin\n"))
        val code = ("if (keepAlive) sendPacketAndFlushBufferedConnection()\n\n").repeat(550)
        assertFalse(code.chunked(181).any { guard.append(id, it) })
        assertFalse(guard.append(id, fence.take(2)))
        assertFalse(guard.append(id, fence.drop(2) + "\n"))
        assertFalse(guard.append(id, "The connection is now closed."))
    }

    @Test
    fun hardLimitCountsOnlyTheCurrentMessageIncludingFencedCode() {
        val guard = StreamRepetitionGuard()
        val id = Uuid.random()
        val fence = "```"
        assertFalse(guard.append(id, "$fence\n" + "x".repeat(63_996)))
        assertTrue(guard.append(id, "x"))
        assertFalse(guard.append(Uuid.random(), "New assistant message"))
    }

    @Test
    fun limitsAnOversizedDeltaBeforeMergingAndPreservesPriorText() {
        val guard = StreamRepetitionGuard()
        val user = UIMessage.user("Keep going")
        val initial = "```\n" + "x".repeat(63_993)
        val before = guard.applyChunk(listOf(user), chunk(UIMessagePart.Text(initial)))
        assertFalse(before.stopped)
        val metadata = buildJsonObject {
            put("thoughtSignature", "original-provider-signature")
            put("other", "retained")
        }
        val oversized = guard.applyChunk(
            before.messages,
            chunk(
                UIMessagePart.Reasoning("Reasoning"),
                UIMessagePart.Text("甲乙" + String(Character.toChars(0x1F600)) + "丙", metadata),
            ),
        )
        assertTrue(oversized.stopped)
        assertEquals(user, oversized.messages.first())
        val result = oversized.messages.last()
        val accepted = result.parts
        assertEquals("Reasoning", (accepted[1] as UIMessagePart.Reasoning).reasoning)
        assertEquals(UIMessagePart.Text("甲乙", buildJsonObject { put("other", "retained") }), accepted[2])
        assertEquals(initial + "甲乙", result.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
        assertEquals(63_999, result.parts.filterIsInstance<UIMessagePart.Text>().sumOf { it.text.length })
    }

    @Test
    fun countsExistingTextWhenStartingAStreamOnAnExistingAssistant() {
        val guard = StreamRepetitionGuard()
        val retained = "```\n" + "x".repeat(63_994)
        val assistant = UIMessage.assistant(retained)
        val update = guard.applyChunk(listOf(assistant), chunk(UIMessagePart.Text("ab!")))
        assertTrue(update.stopped)
        assertEquals(retained + "ab", update.messages.single().toText())
    }

    @Test
    fun retainsToolFollowingTextCutoffInSameChunk() {
        val tool = UIMessagePart.Tool("keep", "get_time", "")
        val update = StreamRepetitionGuard().applyChunk(
            listOf(UIMessage.user("continue")),
            chunk(UIMessagePart.Text("Repeated prose.".repeat(8)), tool),
        )
        assertTrue(update.stopped)
        assertEquals(tool, update.messages.last().getTools().single())
    }

    @Test
    fun scheduleTimesAndTableRowsDoNotTriggerProseHeuristics() {
        val schedule = (10..39).joinToString("\n") { "- 12:$it 检查水温并记录当前的设备运行状态。" }
        assertFalse(trips(schedule))
        assertFalse(trips("| 12:00 | 检查水温并记录当前的设备运行状态。 |\n".repeat(16)))
    }

    private fun chunk(vararg parts: UIMessagePart): MessageChunk =
        MessageChunk("chunk", "model", listOf(UIMessageChoice(0, UIMessage.assistant("").copy(parts = parts.toList()), null, null)))

    private fun trips(text: String): Boolean {
        val guard = StreamRepetitionGuard()
        val id = Uuid.random()
        return text.chunked(113).any { guard.append(id, it) }
    }

    private fun normalProse(length: Int): String {
        val first = listOf("Mara", "Jules", "Ada", "Ravi", "Nika", "Linh", "Tariq", "Evan")
        val last = listOf("Pike", "Rowan", "Shaw", "Frost", "Khan", "Reed", "Park", "Stone")
        return (0 until 120).joinToString("\n\n") { index ->
            val name = first[index % first.size] + " " + last[index / first.size % last.size]
            val scene = if (index < 64) "harbor" else "market"
            "$name left the $scene just before dusk. A letter had arrived while the lamps were being lit, " +
                "and its last sentence changed how the next morning would begin."
        }.take(length)
    }
}
