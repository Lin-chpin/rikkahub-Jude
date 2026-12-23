package me.rerere.rikkahub.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.applyTimeReminder
import me.rerere.rikkahub.data.model.CompressionTimeMode
import org.junit.Assert.*
import org.junit.Test

class CompressionTimeProjectionTest {
    private fun history() = listOf(
        UIMessage.user("酒馆相识，宴会次日出发。").copy(createdAt = LocalDateTime.parse("2026-12-06T09:00:00")),
        UIMessage.assistant("回忆三年前的相遇。").copy(createdAt = LocalDateTime.parse("2026-12-08T09:00:00")),
        UIMessage.user("到达森林。").copy(createdAt = LocalDateTime.parse("2026-12-09T09:00:00")),
    )

    @Test fun realCompressionReusesChatUserAnchorsWithoutAssistantDatesOrRelativeCalendarLabels() {
        val messages = history()
        val before = Json.encodeToString(messages)
        val normal = applyTimeReminder(messages)
        val projected = renderConversationCompressionInput(messages, LocalDate.parse("2026-12-09"),
            CompressionSpeakers("Alice", "Bob"), CompressionTimeMode.REAL_TIME)
        for (message in normal) {
            for (part in message.parts.filterIsInstance<UIMessagePart.Text>()) {
                if (part.text.contains("<current_time>") || part.text.contains("<time_anchor>")) {
                    assertTrue(projected.contains(part.text.trim()))
                }
            }
        }
        assertEquals(2, Regex("<current_time>").findAll(projected).count())
        assertFalse(projected.contains("2026-12-08"))
        assertFalse(projected.contains("3天前"))
        assertFalse(projected.contains("[今天"))
        assertTrue(projected.indexOf("[Alice]") < projected.indexOf("[Bob]"))
        assertEquals(before, Json.encodeToString(messages))
        assertEquals(projected, renderConversationCompressionInput(messages, LocalDate.parse("2040-01-01"),
            CompressionSpeakers("Alice", "Bob"), CompressionTimeMode.REAL_TIME))
    }

    @Test fun switchingModesReprojectsOnlyTheRequestAndKeepsStoryRelationsAndOriginalTimestamps() {
        val messages = history()
        val before = Json.encodeToString(messages)
        val story = renderConversationCompressionInput(messages, timeMode = CompressionTimeMode.STORY_TIME)
        assertFalse(story.contains("2026-12"))
        assertFalse(story.contains("<current_time>"))
        assertTrue(story.contains("宴会次日"))
        assertTrue(story.contains("回忆三年前"))
        assertTrue(story.indexOf("酒馆相识") < story.indexOf("到达森林"))
        val real = renderConversationCompressionInput(messages)
        assertTrue(real.contains("2026-12-06 09:00:00"))
        assertEquals(story, renderConversationCompressionInput(messages, timeMode = CompressionTimeMode.STORY_TIME))
        assertEquals(before, Json.encodeToString(messages))
    }

    @Test fun sharedTimeProjectionDoesNotResurrectBlankMessagesOrDuplicateSystemReceipts() {
        val messages = listOf(UIMessage.user(" "), UIMessage.system("receipt"), UIMessage.system("receipt"))
        val entries = renderConversationCompressionMessages(messages, LocalDate.parse("2026-12-09"))
        assertEquals(listOf("[SYSTEM]: receipt"), entries)
    }
}
