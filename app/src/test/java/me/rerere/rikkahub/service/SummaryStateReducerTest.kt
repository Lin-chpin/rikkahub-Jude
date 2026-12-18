package me.rerere.rikkahub.service

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.model.CompressedSummaryState
import me.rerere.rikkahub.data.model.EntryAdd
import me.rerere.rikkahub.data.model.EntryDelete
import me.rerere.rikkahub.data.model.EntryMerge
import me.rerere.rikkahub.data.model.EntryUpdate
import me.rerere.rikkahub.data.model.Section
import me.rerere.rikkahub.data.model.SummaryEntry
import me.rerere.rikkahub.data.model.SummaryPatch
import org.junit.Assert.*
import org.junit.Test

class SummaryStateReducerTest {
    private val state = CompressedSummaryState(
        compressionEpoch = 3,
        stableFacts = listOf(
            SummaryEntry("F1", "语言", "中文", 0, 0),
            SummaryEntry("F2", "生图", "旧规则", 1, 2),
        ),
        recentEvents = listOf(
            SummaryEntry("E1", "纠错", "纠正风格", 0, 1, "12-16"),
            SummaryEntry("E7", "构图", "确认构图", 2, 2),
        ),
        openTodos = listOf(SummaryEntry("T1", "投递", "准备简历", 1, 1)),
    )
    private val merge = EntryMerge(
        listOf("F2", "E1", "E7"), Section.STABLE_FACTS, "F2", "生图", "横向水彩",
    )

    @Test fun crossSectionMergePreservesUntouchedEntriesAndNeverRecyclesDeletedIds() {
        val reduction = SummaryStateReducer.apply(state, SummaryPatch(merges = listOf(merge)), allowAdds = false)
        val next = reduction.state
        assertEquals(4, next.compressionEpoch)
        assertEquals(2, reduction.removedCount)
        assertEquals(1, reduction.mergedCount)
        assertEquals(listOf(state.stableFacts.first(), SummaryEntry("F2", "生图", "横向水彩", 1, 4)), next.stableFacts)
        assertEquals(state.openTodos, next.openTodos)
        assertTrue(next.recentEvents.isEmpty())

        val restored = Json.decodeFromString<CompressedSummaryState>(Json.encodeToString(next))
        val add = EntryAdd(Section.RECENT_EVENTS, "面试", "已约好", "12-17")
        val event = SummaryStateReducer.apply(restored, SummaryPatch(adds = listOf(add))).state.recentEvents.single()
        assertEquals(SummaryEntry("E8", "面试", "已约好", 5, 5, "12-17"), event)
    }

    @Test fun unknownIdsAndWrongSectionTargetsCannotRemoveValidSources() {
        val patch = SummaryPatch(
            merges = listOf(
                merge.copy(sourceIds = listOf("E1", "E99")),
                merge.copy(targetId = "F99"),
                merge.copy(targetId = "T1"),
            ),
            updates = listOf(EntryUpdate("bad", content = "忽略")),
            deletes = listOf(EntryDelete("T2", "忽略")),
        )
        val reduction = SummaryStateReducer.apply(state, patch)
        assertEquals(0, reduction.removedCount)
        assertEquals(0, reduction.mergedCount)
        assertEquals(state.renderForPrompt(), reduction.state.renderForPrompt())
        assertEquals(4, reduction.state.compressionEpoch)
    }

    @Test fun updatesFollowMergesAndDeletesPrecedeAdds() {
        val patch = SummaryPatch(
            merges = listOf(merge),
            updates = listOf(EntryUpdate("F2", content = "纵向水彩"), EntryUpdate("E1", content = "不能复活")),
            deletes = listOf(EntryDelete("T1", "已完成")),
            adds = listOf(EntryAdd(Section.OPEN_TODOS, "投递", "新公司")),
        )
        val result = SummaryStateReducer.apply(state, patch)
        assertEquals(3, result.removedCount)
        assertTrue(result.state.recentEvents.isEmpty())
        assertEquals("纵向水彩", result.state.stableFacts.last().content)
        assertEquals("T2", result.state.openTodos.single().id)
    }

    @Test fun bootstrapCombinesSameTopicWithoutTruncatingContent() {
        val longText = "内容".repeat(10_000)
        val initial = SummaryStateReducer.bootstrap(
            listOf(
                EntryAdd(Section.STABLE_FACTS, "语言", "中文"),
                EntryAdd(Section.STABLE_FACTS, "语言", longText),
            ),
        )
        assertEquals(0, initial.compressionEpoch)
        assertEquals(SummaryEntry("F1", "语言", "中文\n$longText", 0, 0), initial.stableFacts.single())
        assertThrows(IllegalArgumentException::class.java) {
            SummaryStateReducer.apply(state, SummaryPatch(updates = listOf(EntryUpdate("F2", "语言", "合并"))))
        }
    }

    @Test fun auditRequiresExplicitStaleDecisionWhileNormalCompressionOnlyAgesEntries() {
        val patchView = state.renderForPatch()
        assertEquals(1, patchView.split("[stale_candidate]").size - 1)
        assertTrue(patchView.contains("\"age\":2"))
        val aged = SummaryStateReducer.apply(state, SummaryPatch()).state
        assertEquals(state.recentEvents, aged.recentEvents)
        assertTrue(aged.recentEvents.all(aged::isStale))
        assertThrows(IllegalArgumentException::class.java) {
            SummaryStateReducer.apply(state, SummaryPatch(), allowAdds = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SummaryStateReducer.apply(
                state, SummaryPatch(merges = listOf(merge), adds = listOf(EntryAdd(Section.OPEN_TODOS, "新增", "计划"))),
                allowAdds = false,
            )
        }
        val keep = SummaryPatch(updates = listOf(EntryUpdate("E1", content = "纠正风格")))
        val next = SummaryStateReducer.apply(state, keep, allowAdds = false).state
        assertFalse(next.isStale(next.recentEvents.first()))
        assertEquals(4, next.recentEvents.first().updatedEpoch)
        assertEquals(state.renderForPrompt(), next.renderForPrompt())
    }

    @Test fun promptProjectionOmitsInternalMetadataAndInvalidStateIsRejected() {
        assertEquals(
            "[前情摘要]\n\n### 稳定事实\n- 语言：中文\n- 生图：旧规则" +
                "\n\n### 近期发展\n- 12-16 纠错：纠正风格\n- 构图：确认构图\n\n### 当前待办\n- 投递：准备简历",
            state.renderForPrompt(),
        )
        assertFalse(state.copy(schemaVersion = 2).isValid())
        assertFalse(state.copy(stableFacts = state.openTodos).isValid())
        assertFalse(state.copy(compressionEpoch = 1).isValid())
        assertFalse(state.copy(openTodos = state.openTodos + state.openTodos).isValid())
    }

    @Test fun mergingRecentEventsWithoutTargetIdPreservesLatestEventDate() {
        val merged = SummaryStateReducer.apply(
            state,
            SummaryPatch(
                merges = listOf(
                    EntryMerge(listOf("E1", "E7"), Section.RECENT_EVENTS, null, "绘图进展", "已纠错并确认构图"),
                ),
            ),
        ).state
        assertEquals(SummaryEntry("E8", "绘图进展", "已纠错并确认构图", 4, 4, "12-16"), merged.recentEvents.single())
    }

    @Test fun mergingRecentEventsWithTargetIdUsesLatestDateAcrossNewYear() {
        val isoState = CompressedSummaryState(
            compressionEpoch = 2,
            recentEvents = listOf(
                SummaryEntry("E1", "进展A", "年末提交", 0, 1, "2026-12-16"),
                SummaryEntry("E2", "进展B", "元旦跟进", 1, 2, "2027-01-02"),
            ),
        )
        val isoMerged = SummaryStateReducer.apply(
            isoState,
            SummaryPatch(
                merges = listOf(
                    EntryMerge(listOf("E1", "E2"), Section.RECENT_EVENTS, "E1", "进展", "年末提交并元旦跟进"),
                ),
            ),
        ).state
        assertEquals(SummaryEntry("E1", "进展", "年末提交并元旦跟进", 0, 3, "2027-01-02"), isoMerged.recentEvents.single())

        val legacyState = CompressedSummaryState(
            compressionEpoch = 2,
            recentEvents = listOf(
                SummaryEntry("E1", "进展A", "年末提交", 0, 1, "12-16"),
                SummaryEntry("E2", "进展B", "元旦跟进", 1, 2, "01-02"),
            ),
        )
        val legacyMerged = SummaryStateReducer.apply(
            legacyState,
            SummaryPatch(
                merges = listOf(
                    EntryMerge(listOf("E1", "E2"), Section.RECENT_EVENTS, "E1", "进展", "年末提交并元旦跟进"),
                ),
            ),
        ).state
        assertEquals(SummaryEntry("E1", "进展", "年末提交并元旦跟进", 0, 3, "01-02"), legacyMerged.recentEvents.single())
    }

    @Test fun duplicateLeadingEventDateIsStrippedInReducerAndRender() {
        val bootstrapped = SummaryStateReducer.bootstrap(
            listOf(
                EntryAdd(Section.RECENT_EVENTS, "12-16 12-16 面试准备", "12-16 完成简历修改", "12-16"),
                EntryAdd(Section.RECENT_EVENTS, "12-16 架构复盘", "2026-12-16 对齐方案", "2026-12-16"),
                EntryAdd(Section.RECENT_EVENTS, "12-16至12-18 行程", "12-17 出发", "12-16"),
            ),
        )
        assertEquals("面试准备", bootstrapped.recentEvents[0].topic)
        assertEquals("完成简历修改", bootstrapped.recentEvents[0].content)
        assertEquals("架构复盘", bootstrapped.recentEvents[1].topic)
        assertEquals("对齐方案", bootstrapped.recentEvents[1].content)
        assertEquals("12-16至12-18 行程", bootstrapped.recentEvents[2].topic)
        assertEquals("12-17 出发", bootstrapped.recentEvents[2].content)

        val updated = SummaryStateReducer.apply(
            bootstrapped,
            SummaryPatch(
                updates = listOf(EntryUpdate("E1", "[12-16] 面试复盘", "12-16：补充项目细节")),
            ),
        ).state
        assertEquals("面试复盘", updated.recentEvents[0].topic)
        assertEquals("补充项目细节", updated.recentEvents[0].content)

        val merged = SummaryStateReducer.apply(
            updated,
            SummaryPatch(
                merges = listOf(EntryMerge(listOf("E1", "E2"), Section.RECENT_EVENTS, "E1", "2026-12-16 综合复盘", "12-16 合并记录")),
            ),
        ).state
        assertEquals("综合复盘", merged.recentEvents[0].topic)
        assertEquals("合并记录", merged.recentEvents[0].content)

        // Persisted legacy state with duplicate date prefix also renders cleanly without repeating the date.
        val legacyPersisted = CompressedSummaryState(
            compressionEpoch = 1,
            recentEvents = listOf(
                SummaryEntry("E1", "12-16 面试", "12-16 通过一面", 0, 1, "12-16"),
                SummaryEntry("E2", "12-16", "全天复盘", 0, 1, "12-16"),
            ),
        )
        val rendered = legacyPersisted.renderForPrompt()
        assertTrue(rendered.contains("\n- 12-16 面试：通过一面"))
        assertFalse(rendered.contains("12-16 12-16"))
        assertTrue(rendered.contains("\n- 12-16：全天复盘"))
    }
}
