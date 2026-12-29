package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.ui.pages.chat.needsSummaryRetry
import org.junit.Assert.*
import org.junit.Test

class McpTaskRecordCardTest {
    @Test
    fun formatsCardAndDetailCountsWithTheSamePrecision() {
        for ((count, expected) in listOf(
            999L to "999", 1000L to "1.0K", 2928L to "2.9K", 269666L to "269.7K",
            1000000L to "1.00M", 1250000L to "1.25M",
        )) assertEquals(expected, formatCompactTokenCount(count))
    }

    @Test
    fun retryOnlyForEndedUnfinishedRecordsIncludingLegacyOnes() {
        val empty = McpTaskRecord("task", "server", "demo", startedAtMs = 0, active = false)
        assertFalse(empty.needsSummaryRetry())
        assertTrue(empty.copy(summaryFailed = true).needsSummaryRetry())
        val legacy = empty.copy(rollingNotes = listOf("进展"))
        assertTrue(legacy.needsSummaryRetry())
        assertFalse(legacy.copy(active = true).needsSummaryRetry())
        assertFalse(legacy.copy(summary = "已整理").needsSummaryRetry())
    }
}
