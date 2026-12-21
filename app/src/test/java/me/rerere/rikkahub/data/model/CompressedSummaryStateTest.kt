package me.rerere.rikkahub.data.model

import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.service.SummaryStateReducer
import org.junit.Assert.*
import org.junit.Test

class CompressedSummaryStateTest {
    private val today = LocalDate(2027, 1, 2)

    @Test fun rangeDatesAreShownOnceAndOldRenderersRemainExact() {
        val state = CompressedSummaryState(recentEvents = listOf(
            SummaryEntry("E1", "12-17至12-18 行程", "12-17出发", 0, 0, "2026-12-17"),
            SummaryEntry("E2", "2026-12-17 ～ 12-18 住宿", "已订好", 0, 0, "12-17"),
            SummaryEntry("E3", "12-19到12-20 讲座", "安排中", 0, 0, "2026-12-17"),
        ))
        val rendered = state.renderForPrompt()
        assertTrue("- 12-17至12-18 行程：出发" in rendered)
        assertTrue("- 2026-12-17 ～ 12-18 住宿：已订好" in rendered)
        assertTrue("- 2026-12-17 12-19到12-20 讲座：安排中" in rendered)
        assertTrue("- 2026-12-17 12-17至12-18 行程：出发" in state.renderForPromptBeforeRanges())
        assertTrue("- 2026-12-17 12-17至12-18 行程：12-17出发" in state.renderForPromptLegacyRaw())
    }

    @Test fun rangeIncludesInteriorDatesAcrossNewYearButRespectsExplicitYears() {
        val state = CompressedSummaryState(recentEvents = listOf(
            SummaryEntry("E1", "12-30至01-03假期", "返程", 0, 0, "2027-01-01"),
            SummaryEntry("E2", "2026-12-30至01-03旅行", "出发", 0, 0, "2027-12-31"),
            SummaryEntry("E3", "12-16至12-20面试", "初试", 0, 0, "2026-12-18"),
        ))
        val text = state.renderForPrompt()
        assertTrue("- 12-30至01-03假期：返程" in text)
        assertTrue("- 2027-12-31 2026-12-30至01-03旅行：出发" in text)
        assertTrue("- 12-16至12-20面试：初试" in text)
    }

    @Test fun mergedEventKeepsLatestDateAndDoesNotLeakAuditFieldsIntoSummary() {
        val state = CompressedSummaryState(compressionEpoch = 4, recentEvents = listOf(
            SummaryEntry("E1", "预约", "预约面试", 1, 1, "2026-12-26"),
            SummaryEntry("E2", "确认", "确认时间", 1, 1, "2027-01-01"),
        ))
        val merged = SummaryStateReducer.apply(
            state, SummaryPatch(merges = listOf(
                EntryMerge(listOf("E1", "E2"), Section.RECENT_EVENTS, "E1", "面试", "已确认时间"),
            )), allowAdds = false, requireStaleDecisions = false, advanceEpoch = false, today = today,
        )
        assertEquals(4, merged.state.compressionEpoch)
        assertTrue(merged.deletedIds.isEmpty())
        assertEquals(1, merged.removedCount)
        val entry = Json.parseToJsonElement(merged.state.renderForPatch(today)).jsonObject
            .getValue("RECENT_EVENTS").jsonArray.single().jsonObject
        assertEquals("1", entry.getValue("daysAgo").jsonPrimitive.content)
        assertFalse("status" in entry)
        val text = merged.state.renderForPrompt()
        assertTrue("- 2027-01-01 面试：已确认时间" in text)
        assertFalse("daysAgo" in text)
    }

    @Test fun shortDatesAndMissingDatesUseDifferentAgeClocks() {
        val state = CompressedSummaryState(compressionEpoch = 4, recentEvents = listOf(
            SummaryEntry("E1", "未满七天", "保留", 0, 0, "12-27"),
            SummaryEntry("E2", "满七天", "审计", 4, 4, "12-26"),
            SummaryEntry("E3", "未知日期", "按轮次", 0, 2),
        ))
        val events = Json.parseToJsonElement(state.renderForPatch(today)).jsonObject
            .getValue("RECENT_EVENTS").jsonArray.map { it.jsonObject }
        assertEquals(listOf("6", "7", null), events.map { it["daysAgo"]?.jsonPrimitive?.content })
        assertEquals(listOf(false, true, true), events.map { "status" in it })
    }
}
