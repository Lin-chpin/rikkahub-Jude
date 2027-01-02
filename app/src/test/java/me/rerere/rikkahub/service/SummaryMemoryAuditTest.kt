package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.CompressedSummaryState
import me.rerere.rikkahub.data.model.SummaryEntry
import me.rerere.rikkahub.data.model.CompressionTimeMode
import org.junit.Assert.*
import org.junit.Test

class SummaryMemoryAuditTest {
    private fun entry(id: String, topic: String, content: String) = SummaryEntry(id, topic, content, 0, 0)

    @Test fun onlyExactRealTimeDuplicatesCanBePruned() {
        val body = "计划这周三上午九点去参加线下见面会"
        val known = listOf(MemoryDedupeTarget(false, "见面会", emptyList(), body))
        val exact = entry("E1", "计划", body)
        val change = entry("E2", "取消", "$body，但已取消")
        val state = CompressedSummaryState(recentEvents = listOf(exact, change))
        assertEquals(state to 0, pruneHighConfidenceMemoryDuplicates(state, known, emptyList(), CompressionTimeMode.STORY_TIME))
        assertEquals(listOf(change), pruneHighConfidenceMemoryDuplicates(
            state, known, emptyList(), CompressionTimeMode.REAL_TIME,
        ).first.recentEvents)
    }

    @Test fun broadJobKeywordsRequireCorroboratingBodyOverlap() {
        val memory = MemoryDedupeTarget(true, "求职选岗诉求与底线", listOf("求职", "简历", "岗位"),
            "选择岗位首先考虑通勤距离和稳定性，简历注明不接受异地办公")
        val events = listOf(
            entry("E5", "求职进展与吃瓜", "简历投完后聊起同学的八卦"),
            entry("E18", "求职与配图误读", "今天把岗位配图误认为公司大楼"),
        )
        val snapshot = CompressedSummaryState(recentEvents = events)
        assertTrue(detectSummaryStateOverlaps(snapshot, listOf(memory), emptyList()).isEmpty())
        val matching = events.first().copy(content = "简历注明新的工作要求")
        val hits = detectSummaryStateOverlaps(snapshot.copy(recentEvents = listOf(matching)), listOf(memory), emptyList())
        assertTrue(hits.single().startsWith("Entry E5("))
    }

    // Distinct suffixes fix the smaller trigram denominator without copying private conversation text.
    private fun padded(prefix: String, total: Int, base: Int): String =
        prefix + (0 until total - prefix.length).joinToString("") { (base + it).toChar().toString() }

    @Test fun twoKeywordsAndFiveSparsePairsDoNotEstablishMemoryOverlap() {
        // The common four-character run contributes two triples. Two isolated pairs bring the total to five.
        val item = entry("E18", "设计岗位", padded("项目管理甲界面乙团队", 74, 0x6000))
        val memory = MemoryDedupeTarget(true, "岗位要求", listOf("设计", "岗位"),
            padded("项目管理丙界面丁团队", 74, 0x7000))
        val snapshot = CompressedSummaryState(recentEvents = listOf(item))
        assertTrue(detectSummaryStateOverlaps(snapshot, listOf(memory), emptyList()).isEmpty())
        val dense = item.copy(content = "项目管理甲界面乙团队")
        assertEquals(1, detectSummaryStateOverlaps(snapshot.copy(recentEvents = listOf(dense)),
            listOf(memory), emptyList()).size)
    }

    @Test fun oneSharedEnglishWordDoesNotOutvoteDifferentFacts() {
        val events = listOf(
            entry("E5", "演示", "测试 Harness 工具"),
            entry("E18", "会议", "加入 harness 团队"),
        )
        val snapshot = CompressedSummaryState(recentEvents = events)
        assertTrue(detectSummaryStateOverlaps(snapshot, emptyList(), emptyList()).isEmpty())
        val copies = events.map { it.copy(content = "Schedule the next interview") }
        assertEquals(1, detectSummaryStateOverlaps(snapshot.copy(recentEvents = copies), emptyList(), emptyList()).size)
    }

    @Test fun sharedPhrasesAndSharedTopicsAreNotEquivalentToDuplicateEvents() {
        val events = listOf(
            entry("E4", "预约", padded("双方商定下周一", 36, 0x6000)),
            entry("E17", "返程", padded("双方商定下周一", 36, 0x7000)),
            entry("E11", "文件整理", padded("约好发布新版之后去散步", 33, 0x6100)),
            entry("E22", "出行安排", padded("约好发布新版之后去散步", 33, 0x7100)),
            entry("E10", "每月读书会讨论", "这次活动人数有限"),
            entry("E20", "每月读书会复盘", "下次邀请新作者"),
        )
        val snapshot = CompressedSummaryState(recentEvents = events)
        assertTrue(detectSummaryStateOverlaps(snapshot, emptyList(), emptyList()).isEmpty())
        assertEquals(listOf("E10 and E20"), summaryTopicReviewHints(snapshot))
        val duplicate = events.last().copy(content = events[4].content)
        val same = snapshot.copy(recentEvents = listOf(events[4], duplicate))
        assertTrue(summaryTopicReviewHints(same).isEmpty())
        assertEquals(1, detectSummaryStateOverlaps(same, emptyList(), emptyList()).size)
    }

    @Test fun paraphrasesUseLowerRecallThresholdsAndStableIds() {
        val relation = "醒来主动找人禁止找借口"
        val sharing = "发朋友圈时主动分享当天的感受"
        val skill = "生图使用柔和自然光与低饱和配色"
        val snapshot = CompressedSummaryState(stableFacts = listOf(
            entry("F6", "关系规则", padded(relation, 62, 0x6000)),
            entry("F13", "发朋友圈与主动分享频率规则", padded(sharing, 56, 0x6100)),
            entry("F2", "生图审美偏好", skill),
        ))
        val memory = MemoryDedupeTarget(true, "醒来主动找人与禁止找借口复盘", emptyList(), padded(relation, 62, 0x7000))
        val mode = ResidentPromptTarget("resident_mode", "分享思考链", padded(sharing, 56, 0x7100))
        val image = ResidentPromptTarget("resident_skill", "generate-image-workflow", skill)
        val hits = detectSummaryStateOverlaps(snapshot, listOf(memory), listOf(mode, image))
        assertEquals(3, hits.size)
        assertTrue(hits.any { "Entry F6(" in it && "overlaps memory" in it })
        assertTrue(hits.any { "Entry F13(" in it && "resident_mode [分享思考链]" in it })
        assertTrue(hits.any { "Entry F2(" in it && "resident_skill" in it })
        assertFalse(hits.any { "Line " in it })
    }

    @Test fun flagsSameSectionTopicsCrossSectionCopiesAndDatedFacts() {
        val plan = "圣诞版应用需要在年底之前完成打包交付"
        val snapshot = CompressedSummaryState(
            stableFacts = listOf(
                entry("F5", "短句与引用约束", "每句尽量简短，引用保留原文"),
                entry("F14", "短句约束与颜文字规范补充", "每句尽量简短，颜文字只用一个"),
                entry("F11", "年终计划", plan),
                entry("F9", "饮食与健康", "12-18空气炸锅自制奶茶，12-19吃榴莲披萨配奶茶"),
                entry("F3", "出行", "2026-12-20当天返回"),
                entry("F4", "编号", "编号112-196"),
            ),
            recentEvents = listOf(
                entry("E10", "人机恋圈子讨论", "聊到圈内冷处理争论"),
                entry("E20", "人机恋圈子与冷处理", "圈内冷处理引发分歧"),
            ),
            openTodos = listOf(entry("T2", "圣诞版App", plan)),
        )
        val hits = detectSummaryStateOverlaps(snapshot, emptyList(), emptyList())
        for (pair in listOf("F5 <-> F14", "F11 <-> T2", "E10 <-> E20")) {
            assertTrue(pair, hits.any { "Internal duplicate: $pair" in it })
        }
        for (id in listOf("F9", "F3")) assertTrue(hits.any { "Dated detail in STABLE_FACTS: $id" in it })
        assertFalse(hits.any { "F4" in it })
    }
}
