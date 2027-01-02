package me.rerere.rikkahub.service

import kotlinx.datetime.LocalDate
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.model.CompressionTimeMode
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
    @Test fun realTimeExpiresDatedEventsAfterPromotionsAndDateUpdatesThenSorts() {
        val date = LocalDate(2027, 1, 10)
        val events = listOf(
            SummaryEntry("E9", "无日期的记录", "留待审阅", 0, 0),
            SummaryEntry("E2", "过期琐事", "吃了午饭", 0, 0, "2027-01-03"),
            SummaryEntry("E3", "长期边界", "搬家后仍有效", 0, 0, "2027-01-02"),
            SummaryEntry("E4", "再次跟进", "旧进度", 0, 0, "2027-01-02"),
            SummaryEntry("E7", "同日较后", "B", 0, 0, "2027-01-04"),
            SummaryEntry("E5", "同日较前", "A", 0, 0, "2027-01-04"),
        )
        val original = CompressedSummaryState(recentEvents = events)
        val result = SummaryStateReducer.apply(original, SummaryPatch(
            merges = listOf(EntryMerge(listOf("E3"), Section.STABLE_FACTS, topic = "长期边界", content = "搬家后仍有效")),
            updates = listOf(EntryUpdate("E4", content = "今天收到确认", eventDate = "2027-01-10")),
        ), today = date)
        assertEquals(setOf("E2"), result.deletedIds)
        assertEquals(listOf("E5", "E7", "E4", "E9"), result.state.recentEvents.map { it.id })
        assertEquals("长期边界", result.state.stableFacts.single().topic)
        assertEquals(events, SummaryStateReducer.apply(
            original, SummaryPatch(), today = date, timeMode = CompressionTimeMode.STORY_TIME,
        ).state.recentEvents)
        assertTrue(original.renderForPrompt().indexOf("无日期的记录") < original.renderForPrompt().indexOf("过期琐事"))
    }

    @Test fun storyBootstrapAndIncrementalAddsRejectDifferentEventsWithTheSameTopic() {
        val mode = CompressionTimeMode.STORY_TIME
        val before = EntryAdd(Section.RECENT_EVENTS, "酒馆", "宴会前 酒馆：初遇", "宴会前")
        val after = EntryAdd(Section.RECENT_EVENTS, "酒馆", "宴会次日 酒馆：重逢", "宴会次日")
        assertThrows(IllegalArgumentException::class.java) {
            SummaryStateReducer.bootstrap(listOf(before, after), today = null, timeMode = mode)
        }
        val state = SummaryStateReducer.bootstrap(listOf(before), today = null, timeMode = mode)
        assertThrows(IllegalArgumentException::class.java) {
            SummaryStateReducer.apply(state, SummaryPatch(adds = listOf(after)), today = null, timeMode = mode)
        }
        val updated = SummaryStateReducer.apply(state, SummaryPatch(adds = listOf(after.copy(topic = "酒馆重逢"))),
            today = null, timeMode = mode).state
        assertEquals(listOf("宴会前", "宴会次日"), updated.recentEvents.map { it.eventDate })
        assertEquals(listOf("初遇", "重逢"), updated.recentEvents.map { it.content.substringAfter("：") })
    }

    @Test fun storyMergesCannotLoseDifferentDatesOrMoveDatedEventsIntoUndatedSections() {
        val mode = CompressionTimeMode.STORY_TIME
        val state = SummaryStateReducer.bootstrap(listOf(
            EntryAdd(Section.RECENT_EVENTS, "初遇", "在酒馆初遇", "宴会前"),
            EntryAdd(Section.RECENT_EVENTS, "重逢", "在酒馆重逢", "宴会次日"),
        ), today = null, timeMode = mode)
        for (target in listOf(Section.RECENT_EVENTS, Section.STABLE_FACTS)) {
            assertThrows(IllegalArgumentException::class.java) {
                SummaryStateReducer.apply(state, SummaryPatch(merges = listOf(
                    EntryMerge(listOf("E1", "E2"), target, topic = "酒馆", content = "初遇并重逢"))),
                    today = null, timeMode = mode)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SummaryStateReducer.apply(state, SummaryPatch(merges = listOf(
                EntryMerge(listOf("E1"), Section.STABLE_FACTS, topic = "相识", content = "已结识"))),
                today = null, timeMode = mode)
        }
        val retained = SummaryStateReducer.apply(state, SummaryPatch(merges = listOf(
            EntryMerge(listOf("E1"), Section.RECENT_EVENTS, topic = "初遇精简", content = "酒馆结识"))),
            today = null, timeMode = mode).state
        assertEquals(setOf("宴会前", "宴会次日"), retained.recentEvents.map { it.eventDate }.toSet())
    }

    private val today = LocalDate(2027, 1, 2)
    private val state = CompressedSummaryState(
        compressionEpoch = 3,
        stableFacts = listOf(
            SummaryEntry("F1", "语言", "中文", 0, 0),
            SummaryEntry("F2", "生图", "旧规则", 1, 2),
        ),
        recentEvents = listOf(
            SummaryEntry("E1", "纠错", "纠正风格", 0, 1, "2026-12-16"),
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
        val add = EntryAdd(Section.RECENT_EVENTS, "面试", "已约好", "12-31")
        val event = SummaryStateReducer.apply(restored, SummaryPatch(adds = listOf(add)), today = today).state.recentEvents.single()
        assertEquals(SummaryEntry("E8", "面试", "已约好", 5, 5, "2026-12-31"), event)
    }

    @Test fun invalidMergeTargetsRequestCorrectionBeforeExpiry() {
        for (id in listOf("F99", "T1")) {
            assertThrows(IllegalArgumentException::class.java) {
                SummaryStateReducer.apply(state, SummaryPatch(merges = listOf(merge.copy(targetId = id))), today = today)
            }
        }
    }

    @Test fun unknownSourceIdsCannotRemoveValidSources() {
        val patch = SummaryPatch(
            merges = listOf(
                merge.copy(sourceIds = listOf("E1", "E99")),
            ),
            updates = listOf(EntryUpdate("bad", content = "忽略")),
            deletes = listOf(EntryDelete("T2", "忽略")),
        )
        val reduction = SummaryStateReducer.apply(state, patch, today = LocalDate(2026, 12, 20))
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

    @Test fun auditRequiresExplicitStaleDecisionForUndatedEvents() {
        val state = state.copy(recentEvents = state.recentEvents.map { it.copy(eventDate = null) })
        val patchView = state.renderForPatch()
        assertEquals(1, patchView.split("[stale_candidate]").size - 1)
        assertTrue(patchView.contains("\"age\":2"))
        val aged = SummaryStateReducer.apply(state, SummaryPatch()).state
        assertEquals(state.recentEvents, aged.recentEvents)
        assertTrue(aged.recentEvents.all { aged.isStale(it) })
        assertThrows(IllegalArgumentException::class.java) {
            SummaryStateReducer.apply(state, SummaryPatch(), allowAdds = false, today = LocalDate(2026, 12, 23))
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
                "\n\n### 近期发展\n- 2026-12-16 纠错：纠正风格\n- 构图：确认构图\n\n### 当前待办\n- 投递：准备简历",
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
            ), today = LocalDate(2026, 12, 20),
        ).state
        assertEquals(SummaryEntry("E8", "绘图进展", "已纠错并确认构图", 4, 4, "2026-12-16"), merged.recentEvents.single())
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
            today = today,
        ).state
        assertEquals(SummaryEntry("E1", "进展", "年末提交并元旦跟进", 0, 3, "2027-01-02"), legacyMerged.recentEvents.single())
    }

    @Test fun mixedEventDatesUseCalendarOrderEvenWhenOldEventWasUpdatedLater() {
        val mixed = state.copy(recentEvents = listOf(
            SummaryEntry("E1", "初稿", "年末完成", 0, 3, "12-31"),
            SummaryEntry("E2", "修改", "元旦确认", 0, 1, "2027-01-01"),
        ))
        val merged = SummaryStateReducer.apply(mixed, SummaryPatch(merges = listOf(
            EntryMerge(listOf("E1", "E2"), Section.RECENT_EVENTS, "E1", "进展", "进展：元旦确认"),
        )), today = today).state.recentEvents.single()
        assertEquals("2027-01-01", merged.eventDate)
        assertEquals("元旦确认", merged.content)
    }

    @Test fun bootstrapAndSubsequentWritesCleanOnlyExactTopicPrefixesInAllSections() {
        val initial = SummaryStateReducer.bootstrap(listOf(
            EntryAdd(Section.STABLE_FACTS, "偏好", "偏好：偏好: 中文"),
            EntryAdd(Section.RECENT_EVENTS, "12-31出行", "12-31出行：返程", "12-31"),
            EntryAdd(Section.OPEN_TODOS, "预约", "预约: 明早挂号"),
            EntryAdd(Section.OPEN_TODOS, "清单", "清单内容：买菜"),
        ), today)
        assertEquals("中文", initial.stableFacts.single().content)
        assertEquals("2026-12-31", initial.recentEvents.single().eventDate)
        assertEquals("返程", initial.recentEvents.single().content)
        assertEquals(listOf("明早挂号", "清单内容：买菜"), initial.openTodos.map { it.content })
        val next = SummaryStateReducer.apply(initial, SummaryPatch(
            updates = listOf(EntryUpdate("F1", content = "偏好：英文")),
            adds = listOf(EntryAdd(Section.RECENT_EVENTS, "出行", "出行：出发", "12-30")),
        ), today = today).state
        assertEquals("英文", next.stableFacts.single().content)
        assertEquals("返程\n出发", next.recentEvents.single().content)
        assertEquals("2026-12-31", next.recentEvents.single().eventDate)
    }

    @Test fun oldChinesePrefixesAreCleanedWithoutChangingAgeOrCollidingTopics() {
        val old = state.copy(recentEvents = listOf(
            SummaryEntry("E1", "12-19榴莲日", "2026-12-19琳琳买了榴莲", 0, 1, "2026-12-19"),
            SummaryEntry("E2", "12-15购物", "12-15买鞋", 0, 2, "12-15"),
            SummaryEntry("E3", "购物", "买菜", 0, 2, "12-16"),
        ))
        val reference = LocalDate(2026, 12, 20)
        val next = SummaryStateReducer.apply(old, SummaryPatch(), today = reference).state
        assertEquals(old.recentEvents[1].copy(content = "买鞋", eventDate = "2026-12-15"), next.recentEvents[0])
        assertEquals(old.recentEvents[2].copy(eventDate = "2026-12-16"), next.recentEvents[1])
        assertEquals(old.recentEvents[0].copy(topic = "榴莲日", content = "琳琳买了榴莲"), next.recentEvents[2])
        assertFalse(next.renderForPatch().contains("12-19榴莲日"))
        val added = SummaryStateReducer.apply(old, SummaryPatch(
            updates = listOf(EntryUpdate("E1", content = "12-19买了榴莲")),
            adds = listOf(EntryAdd(Section.RECENT_EVENTS, "榴莲日", "分给朋友", "2026-12-19")),
        ), today = reference)
        assertEquals(1, added.mergedCount)
        assertEquals("买了榴莲\n分给朋友", added.state.recentEvents.last().content)
        val protected = listOf("12-16点", "12-16至12-18 行程", "12-160", "12-16～18")
        val events = SummaryStateReducer.bootstrap(protected.map { EntryAdd(Section.RECENT_EVENTS, it, it, "12-16") }, today)
        assertEquals(protected, events.recentEvents.map { it.topic })
        assertEquals(protected, events.recentEvents.map { it.content })
    }

    @Test fun calendarAgeWinsAcrossNewYearAndFallsBackOnlyForUnknownDates() {
        val today = LocalDate(2027, 1, 2)
        val events = listOf(
            SummaryEntry("E1", "旧", "上周", 0, 3, "12-26"),
            SummaryEntry("E2", "近", "六天前", 0, 0, "2026-12-27"),
            SummaryEntry("E3", "新", "今天", 0, 0, "01-02"),
            SummaryEntry("E4", "缺", "无日期", 0, 1),
            SummaryEntry("E5", "错", "非法日期", 0, 1, "02-30"),
            SummaryEntry("E6", "将来", "明天", 0, 0, "2027-01-03"),
        )
        val snapshot = state.copy(recentEvents = events)
        assertEquals(listOf("E1", "E4", "E5"), events.filter { snapshot.isStale(it, today) }.map { it.id })
        assertFalse(snapshot.isStale(state.stableFacts.first(), today))
        val view = snapshot.renderForPatch(today)
        assertTrue(view.contains("\"daysAgo\":7,\"status\":\"[stale_candidate]\""))
        assertEquals(4, view.split("\"daysAgo\"").size - 1)
        val dated = snapshot.copy(recentEvents = events.take(3))
        val expired = SummaryStateReducer.apply(dated, SummaryPatch(), allowAdds = false, today = today)
        assertEquals(setOf("E1"), expired.deletedIds)
        assertEquals(1, expired.removedCount)
        val patch = SummaryPatch(updates = listOf(EntryUpdate("E1", content = "仍在跟进", eventDate = "2027-01-01")))
        val result = SummaryStateReducer.apply(dated, patch, allowAdds = false, today = today)
        assertEquals("仍在跟进", result.state.recentEvents.single { it.id == "E1" }.content)
    }

    @Test fun duplicateLeadingEventDateIsStrippedInReducerAndRender() {
        val bootstrapped = SummaryStateReducer.bootstrap(
            listOf(
                EntryAdd(Section.RECENT_EVENTS, "12-16 12-16 面试准备", "12-16 完成简历修改", "12-16"),
                EntryAdd(Section.RECENT_EVENTS, "12-16 架构复盘", "2026-12-16 对齐方案", "2026-12-16"),
                EntryAdd(Section.RECENT_EVENTS, "12-16至12-18 行程", "12-17 出发", "12-16"),
            ),
            today = today,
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
            ), today = LocalDate(2026, 12, 20),
        ).state
        assertEquals("面试复盘", updated.recentEvents[0].topic)
        assertEquals("补充项目细节", updated.recentEvents[0].content)

        val merged = SummaryStateReducer.apply(
            updated,
            SummaryPatch(
                merges = listOf(EntryMerge(listOf("E1", "E2"), Section.RECENT_EVENTS, "E1", "2026-12-16 综合复盘", "12-16 合并记录")),
            ), today = LocalDate(2026, 12, 20),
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

    @Test fun entryUpdateCanAdvanceRecentEventDateAndStripsDuplicatePrefix() {
        val initial = CompressedSummaryState(
            compressionEpoch = 1,
            recentEvents = listOf(SummaryEntry("E1", "电热毯猜想", "19日便秘", 0, 1, "2026-12-19")),
        )
        val updated = SummaryStateReducer.apply(
            initial,
            SummaryPatch(
                updates = listOf(EntryUpdate("E1", "2026-12-20 电热毯与B2", "12-20 尿液变荧光色", "2026-12-20")),
            ),
            today = LocalDate(2026, 12, 22),
        ).state.recentEvents.single()
        assertEquals("2026-12-20", updated.eventDate)
        assertEquals("电热毯与B2", updated.topic)
        assertEquals("尿液变荧光色", updated.content)
    }

    @Test fun expiredEntriesAreCollectedOnlyInRealTimeMode() {
        val initial = CompressedSummaryState(
            compressionEpoch = 1,
            recentEvents = listOf(
                SummaryEntry("E1", "过期事件", "八天前", 0, 1, "2026-12-17"),
                SummaryEntry("E2", "近期事件", "两天前", 0, 1, "2026-12-23"),
            ),
        )
        val realTime = SummaryStateReducer.apply(
            initial,
            SummaryPatch(),
            today = LocalDate(2026, 12, 25),
            timeMode = CompressionTimeMode.REAL_TIME,
        )
        assertEquals(listOf("E1"), realTime.expiredEntries.map { it.id })
        assertEquals(listOf("E2"), realTime.state.recentEvents.map { it.id })

        val storyTime = SummaryStateReducer.apply(
            initial,
            SummaryPatch(),
            today = LocalDate(2026, 12, 25),
            timeMode = CompressionTimeMode.STORY_TIME,
        )
        assertTrue(storyTime.expiredEntries.isEmpty())
        assertEquals(listOf("E1", "E2"), storyTime.state.recentEvents.map { it.id })
    }

    @Test fun partialLazyLoadedConversationPreservesCompressedIdsDuringNormalize() {
        val archivedId = kotlin.uuid.Uuid.random()
        val partial = me.rerere.rikkahub.data.model.Conversation(
            assistantId = kotlin.uuid.Uuid.random(),
            messageNodes = emptyList(),
            compressedMessageNodeIds = setOf(archivedId),
            hasUnloadedCompressedNodes = true,
            unloadedCompressedNodeCount = 1,
        )
        val normalized = partial.normalizeCompressionState()
        assertEquals(setOf(archivedId), normalized.compressedMessageNodeIds)
        assertTrue(normalized.hasCompressedMessages)
    }
}
