package me.rerere.rikkahub.data.ai.transformers

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeReminderTransformerTest {
    private fun turn(minutes: Int, role: MessageRole = MessageRole.USER) =
        UIMessage.user("hello").copy(
            role = role,
            createdAt = LocalDateTime(2026, 12, 12, 10 + minutes / 60, minutes % 60),
        )

    @Test
    fun continuousConversationAnchorsEveryThirtyMinutesAndPreservesOriginalParts() {
        val image = UIMessagePart.Image("file:///sample.jpg")
        val first = turn(0).copy(parts = listOf(image))
        val history = listOf(first, turn(12), turn(29), turn(30), turn(31))
        val result = applyTimeReminder(history)
        assertEquals(history.map { it.id }, result.map { it.id })
        assertEquals(listOf(image), first.parts)
        assertEquals(image, result.first().parts[1])
        assertEquals(listOf(true, false, false, true, false), result.map {
            (it.parts.first() as UIMessagePart.Text).text.startsWith("<time_anchor>")
        })
        assertTrue(result.all { it.toText().endsWith("</current_time>") })
        assertTrue(result.last().toText().contains("10:31:00 (+1m since previous message)"))
        assertFalse(result.first().toText().contains("Current time:"))
    }

    @Test
    fun addingToolAndUserTurnsPreservesSerializedRequestPrefix() {
        val history = listOf(turn(0), turn(18))
        val tool = turn(19, MessageRole.ASSISTANT).copy(parts = listOf(
            UIMessagePart.Tool(toolCallId = "1", toolName = "test", input = "{}", output = emptyList())
        ))
        val original = Json.encodeToString(applyTimeReminder(history)).encodeToByteArray()
        for (extended in listOf(history + tool, history + tool + turn(21))) {
            val result = applyTimeReminder(extended)
            assertEquals(tool, result[2])
            assertArrayEquals(original, Json.encodeToString(result.take(history.size)).encodeToByteArray())
        }
    }

    @Test
    fun heartbeatShowsDistinctUserSilenceOnlyAfterTenExtraMinutes() {
        fun afterHeartbeat(at: Int, end: Int) = applyTimeReminder(
            listOf(turn(0), turn(at, MessageRole.ASSISTANT), turn(end))
        ).last().toText()
        assertTrue(afterHeartbeat(15, 65).contains("+50m since previous message, +1h 5m since user's last message"))
        assertFalse(afterHeartbeat(9, 65).contains("user's last message"))
        assertFalse(afterHeartbeat(10, 29).contains("user's last message"))
        assertTrue(afterHeartbeat(10, 30).contains("+20m since previous message, +30m since user's last message"))
    }

    @Test
    fun rollbackOmitsNegativeGapAndImmediateGapStillTriggersAnchor() {
        val result = applyTimeReminder(listOf(turn(10), turn(0), turn(30)))
        assertFalse(result[1].toText().contains("since"))
        assertTrue(result[1].toText().contains("<current_time>"))
        assertTrue(result.last().toText().contains("<time_anchor>"))
        assertTrue(result.last().toText().contains("+30m since previous message"))
        assertTrue(applyTimeReminder(emptyList()).isEmpty())
    }

    @Test
    fun gapPrecision() {
        assertEquals(
            listOf("<1m", "<1m", "1m", "18m", "1h 55m", "2h", "1d", "1d 23h"),
            listOf(0L, 59L, 60L, 1080L, 6900L, 7200L, 86400L, 169200L).map(::formatGap),
        )
    }
}
