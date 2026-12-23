package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.*
import org.junit.Assert.*
import org.junit.Test

class CompressionTimeModeTest {
    @Test fun storyProjectionKeepsDialogueTimeButOmitsMessageCalendar() {
        val messages = listOf(
            UIMessage.user("永安三年八月初七，两人在酒馆相遇。").copy(createdAt = LocalDateTime.parse("2026-12-06T09:00:00")),
            UIMessage.assistant("回忆三年前的相遇。翌日再去森林。"),
        )
        val story = renderConversationCompressionInput(messages, LocalDate.parse("2026-12-09"),
            timeMode = CompressionTimeMode.STORY_TIME)
        assertTrue(story.contains("永安三年八月初七"))
        assertTrue(story.contains("回忆三年前"))
        assertFalse(story.contains("2026-12-06"))
        assertFalse(story.contains("3天前"))
        val real = renderConversationCompressionInput(messages, LocalDate.parse("2026-12-09"))
        assertTrue(real.contains("<current_time>"))
        assertTrue(real.contains("2026-12-06 09:00:00"))
        assertTrue(messages.first().createdAt.toString().startsWith("2026-12-06"))
    }

    @Test fun storyDatesRemainUnchangedAndNeverExpireByCalendarOrRounds() {
        val adds = listOf(EntryAdd(Section.RECENT_EVENTS, "相遇", "酒馆相识", "08-07"),
            EntryAdd(Section.RECENT_EVENTS, "森林", "进入森林", "相遇次日"))
        val story = SummaryStateReducer.bootstrap(adds, today = null, timeMode = CompressionTimeMode.STORY_TIME)
        assertEquals(listOf("08-07", "相遇次日"), story.recentEvents.map { it.eventDate })
        assertFalse(story.isStale(story.recentEvents.first(), timeMode = CompressionTimeMode.STORY_TIME))
        val aged = story.copy(compressionEpoch = 100)
        assertFalse(aged.isStale(aged.recentEvents.first(), LocalDate.parse("2099-01-01"), CompressionTimeMode.STORY_TIME))
        val projected = aged.renderForPatch(LocalDate.parse("2099-01-01"), CompressionTimeMode.STORY_TIME)
        assertFalse(projected.contains("daysAgo"))
        assertFalse(projected.contains("stale_candidate"))
        assertFalse(projected.contains("compressionEpoch"))
        assertFalse(projected.contains("\"age\""))
        val unchanged = SummaryStateReducer.apply(aged, SummaryPatch(), allowAdds = false,
            today = LocalDate.parse("2099-01-01"), timeMode = CompressionTimeMode.STORY_TIME).state
        assertEquals(aged.recentEvents, unchanged.recentEvents)
        val real = SummaryStateReducer.bootstrap(adds, today = LocalDate.parse("2026-12-09"))
        assertEquals("2026-08-07", real.recentEvents.first().eventDate)
    }

    @Test fun storyWorkflowIgnoresExplicitRealTodayDuringCompressionAndAudit() = runBlocking {
        val prompts = mutableListOf<String>()
        val legacy = ConversationCompressionWorkflow { error("unexpected fallback") }
        val flow = StructuredSummaryWorkflow(legacy, CompressionSpeakers("Alice", "Bob"),
            timeMode = CompressionTimeMode.STORY_TIME) {
            prompts += it
            if (prompts.size == 1)
                """{"adds":[{"section":"RECENT_EVENTS","topic":"酒馆","content":"初次相遇","eventDate":"08-07"}]}"""
            else """{"updates":[{"id":"E1","content":"初次相遇"}]}"""
        }
        val result = flow.compress(listOf("剧情原文"), null, null, "2026-12-09", 2000, "",
            CompressionKnownContextData("", emptyList()), today = LocalDate.parse("2026-12-09"))
        val state = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals("08-07", state.recentEvents.single().eventDate)
        assertFalse(prompts.single().contains("2026-12-09"))
        assertFalse(prompts.single().contains("2026-12-16"))
        assertTrue(prompts.single().contains("Story-time mode"))
        val audited = flow.deduplicate(result.summary, result.stateJson,
            CompressionKnownContextData("", emptyList()), today = LocalDate.parse("2026-12-09"))
        assertEquals("08-07", Json.decodeFromString<CompressedSummaryState>(audited.stateJson!!).recentEvents.single().eventDate)
        assertFalse(prompts.last().contains("daysAgo"))
        assertFalse(prompts.last().contains("[stale_candidate]"))
        assertTrue(prompts.last().contains("Direct deletes are forbidden"))
    }
    @Test fun legacyStoryFallbackDoesNotAttachRealSummaryRange() = runBlocking {
        val requests = mutableListOf<CompressionRequest>()
        val legacy = ConversationCompressionWorkflow(timeMode = CompressionTimeMode.STORY_TIME) {
            requests += it
            "两人在酒馆相遇。"
        }
        legacy.compress(listOf("原文"), "之前的剧情", "2026-12-01 to 2026-12-09", 2000, "")
        assertTrue(requests.all { it.requiredInstructions.contains("Story-time mode") })
        assertFalse(requests.any { (it.content + it.additionalContext).contains("2026-12-01") })
    }

    @Test fun storyCallSummaryKeepsDialogueAndOmitsWallClock() = runBlocking {
        val messages = listOf(UIMessage.user("宴会次日去森林。").copy(createdAt = LocalDateTime.parse("2026-12-06T09:00:00")))
        val prompts = mutableListOf<String>()
        val result = compressVoiceCall(messages, CompressionSpeakers("Alice", "Bob"),
            CompressionKnownContextData("", emptyList()), timeMode = CompressionTimeMode.STORY_TIME) {
            prompts += it
            "宴会次日前往森林。"
        }
        assertTrue(result.contains("宴会次日"))
        assertTrue(prompts.single().contains("Story-time mode"))
        assertFalse(prompts.single().contains("2026-12-06"))
        assertTrue(prompts.single().contains("[Alice]:"))
    }

    @Test fun storyReducerRejectsEventDeletionAndPreservesCompletedTodoOutcomeThroughMerge() {
        val story = SummaryStateReducer.bootstrap(listOf(
            EntryAdd(Section.RECENT_EVENTS, "初遇", "在酒馆初遇"),
            EntryAdd(Section.OPEN_TODOS, "找药", "为同伴寻找药物")), timeMode = CompressionTimeMode.STORY_TIME)
        try {
            SummaryStateReducer.apply(story.copy(compressionEpoch = 100),
                SummaryPatch(deletes = listOf(EntryDelete("E1", "old event"))),
                timeMode = CompressionTimeMode.STORY_TIME)
            fail("Story events cannot be deleted by age")
        } catch (_: IllegalArgumentException) { }
        val completed = SummaryStateReducer.apply(story, SummaryPatch(merges = listOf(
            EntryMerge(listOf("T1"), Section.RECENT_EVENTS, topic = "找到药物", content = "找到药物并救治同伴，发生在酒馆初遇之后")
        )), timeMode = CompressionTimeMode.STORY_TIME).state
        assertEquals(2, completed.recentEvents.size)
        assertEquals("在酒馆初遇", completed.recentEvents.first().content)
        assertTrue(completed.openTodos.isEmpty())
        assertTrue(completed.recentEvents.last().content.contains("初遇之后"))
    }

    @Test fun storyWorkflowRetriesADeletionInsteadOfDiscardingAnIndependentEvent() = runBlocking {
        val original = SummaryStateReducer.bootstrap(listOf(
            EntryAdd(Section.RECENT_EVENTS, "初遇", "在酒馆初遇"),
            EntryAdd(Section.RECENT_EVENTS, "森林", "初遇后同行森林")), timeMode = CompressionTimeMode.STORY_TIME)
            .copy(compressionEpoch = 20)
        var requests = 0
        val flow = StructuredSummaryWorkflow(ConversationCompressionWorkflow { error("unexpected fallback") },
            CompressionSpeakers("Alice", "Bob"), timeMode = CompressionTimeMode.STORY_TIME) {
            requests++
            if (requests == 1) """{"deletes":[{"id":"E1","reason":"too old"}]}"""
            else """{"updates":[{"id":"E2","content":"初遇后同行森林，后来返回酒馆"}]}"""
        }
        val result = flow.compress(listOf("后来返回酒馆"), original.renderForPrompt(), Json.encodeToString(original),
            "unknown", 2000, "", CompressionKnownContextData("", emptyList()))
        val saved = Json.decodeFromString<CompressedSummaryState>(result.stateJson!!)
        assertEquals(2, requests)
        assertEquals("在酒馆初遇", saved.recentEvents.first().content)
        assertEquals(listOf("E1", "E2"), saved.recentEvents.map { it.id })
        assertTrue(saved.recentEvents.last().content.contains("后来返回酒馆"))
    }

    @Test fun storyLengthRefinementRetainsAnEventWhenModelOnlyOffersDeletion() = runBlocking {
        val original = SummaryStateReducer.bootstrap(listOf(
            EntryAdd(Section.RECENT_EVENTS, "森林历险", "独立事件".repeat(4000))),
            timeMode = CompressionTimeMode.STORY_TIME).copy(compressionEpoch = 100)
        val prompts = mutableListOf<String>()
        val flow = StructuredSummaryWorkflow(ConversationCompressionWorkflow { error("unexpected fallback") },
            CompressionSpeakers("Alice", "Bob"), timeMode = CompressionTimeMode.STORY_TIME) {
            prompts += it
            if (prompts.size == 1) """{"updates":[]}""" else """{"deletes":[{"id":"E1","reason":"too long"}]}"""
        }
        val result = flow.deduplicate(original.renderForPrompt(), Json.encodeToString(original),
            CompressionKnownContextData("", emptyList()))
        assertEquals(original.renderForPrompt(), result.summary)
        assertEquals(1, Json.decodeFromString<CompressedSummaryState>(result.stateJson!!).recentEvents.size)
        assertTrue(prompts.size > 1)
        assertTrue(result.shortenOutcome.startsWith("rejected:"))
        assertTrue(prompts.none { it.contains("[stale_candidate]") || it.contains("daysAgo") })
    }

}
