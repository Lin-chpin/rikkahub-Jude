package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.service.estimateCompressionTokens
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationSummaryStatusTest {
    @Test
    fun `formats zero tokens for blank summary`() {
        assertEquals("自动更新 · 0 tokens", formatSummaryStatusWithTokens("自动更新", "   "))
        assertEquals("手动摘要 · 0 tokens", formatSummaryStatusWithTokens("手动摘要", ""))
    }

    @Test
    fun `formats estimated token count using shared compression estimator`() {
        val sample = "[前情摘要]\n### 稳定事实\n- 喜欢喝冰美式，每天上午一杯。"
        val expected = estimateCompressionTokens(sample)
        assertEquals("自动更新 · 约 $expected tokens", formatSummaryStatusWithTokens("自动更新", sample))
    }
}
