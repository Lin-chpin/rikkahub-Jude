package me.rerere.rikkahub.service

import kotlinx.serialization.json.Json
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.withResponseUsage
import me.rerere.rikkahub.data.ai.compressionUsageContextVersion
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class AutoCompressionPolicyTest {
    private fun conversation(usage: TokenUsage? = null) = Conversation(
        assistantId = Uuid.random(),
        messageNodes = listOf(
            MessageNode.of(UIMessage.user("old")),
            MessageNode.of(UIMessage.assistant("reply").copy(usage = usage)),
        ),
    )
    private val config = AutoCompressConfig(enabled = true, keepRecentMessages = 1, triggerTokens = 1000)

    @Test
    fun `only token threshold and retained count control triggering`() {
        assertNull(autoCompressionPlan(conversation(TokenUsage(promptTokens = 800, completionTokens = 199)), config))
        assertEquals(true, autoCompressionPlan(conversation(TokenUsage(promptTokens = 800, completionTokens = 200)), config)?.compressVisibleNodes)
        assertNull(autoCompressionPlan(conversation(TokenUsage(promptTokens = 2000)), config.copy(keepRecentMessages = 2)))
        assertNull(autoCompressionPlan(conversation(TokenUsage(promptTokens = 2000)), config.copy(enabled = false)))
    }

    @Test
    fun `legacy enabled config without threshold skips visible compression`() {
        val legacy = Json.decodeFromString<AutoCompressConfig>("""{"enabled":true,"keepRecentMessages":1}""")
        assertNull(legacy.triggerTokens)
        assertNull(autoCompressionPlan(conversation(TokenUsage(promptTokens = 5000)), legacy))
        assertNull(autoCompressionPlan(conversation(TokenUsage(promptTokens = 5000)), legacy.copy(triggerTokens = 0)))
    }

    @Test
    fun `last tool request usage wins and aggregated total is ignored`() {
        val lastRequest = TokenUsage(promptTokens = 600, completionTokens = 100, totalTokens = 90_000)
        val previous = conversation(TokenUsage(promptTokens = 50_000))
        val last = previous.copy(messageNodes = previous.messageNodes +
            MessageNode.of(UIMessage.assistant("last").copy(usage = lastRequest)))
        assertEquals(700L, currentCompressionContextTokens(last))
        assertNull(autoCompressionPlan(last, config))
        val merged = TokenUsage(promptTokens = 9000, completionTokens = 2000).merge(lastRequest)
        assertEquals(600, merged.promptTokens)
        assertEquals(100, merged.completionTokens)
    }

    @Test
    fun `fallback counts original tool payload and excludes hidden messages`() {
        val base = conversation().copy(compressedSummary = "facts")
        val hidden = MessageNode.of(UIMessage.user("中".repeat(20_000)))
        val small = base.copy(messageNodes = listOf(hidden) + base.messageNodes, compressedMessageNodeIds = setOf(hidden.id))
        assertTrue(currentCompressionContextTokens(small) < 1000)
        assertNull(autoCompressionPlan(small, config))
        val big = small.copy(messageNodes = small.messageNodes + MessageNode.of(UIMessage.user("中".repeat(2000))))
        assertEquals(true, autoCompressionPlan(big, config)?.compressVisibleNodes)
    }

    @Test
    fun `new messages after usage snapshot are included conservatively`() {
        val base = conversation(TokenUsage(promptTokens = 700, completionTokens = 100))
        val appended = base.copy(messageNodes = base.messageNodes + MessageNode.of(UIMessage.user("中".repeat(300))))
        assertTrue(currentCompressionContextTokens(appended) >= 1100)
        assertNotNull(autoCompressionPlan(appended, config))
    }

    @Test
    fun `compression invalidates retained usage until a new response uses the current summary`() {
        val base = conversation(TokenUsage(promptTokens = 80_000, completionTokens = 500))
        val compressed = base.withCompressionResultIfBaseUnchanged(
            expectedSummary = null,
            expectedCompressedNodeIds = emptySet(),
            newSummary = "short stable facts",
            nodeIdsToCompress = setOf(base.messageNodes.first().id),
            newAutoCompressConfig = config,
        )!!
        val next = compressed.copy(messageNodes = compressed.messageNodes + MessageNode.of(UIMessage.user("new")))
        assertTrue(currentCompressionContextTokens(next) < 1000)
        assertNull(autoCompressionPlan(next, config))
        val usageMessage = UIMessage.assistant("fresh").withResponseUsage(
            TokenUsage(promptTokens = 800, completionTokens = 200),
            compressionUsageContextVersion(next.compressedSummary, next.activeCompressedMessageNodeIds),
        )
        val generated = next.copy(messageNodes = next.messageNodes + MessageNode.of(usageMessage))
        assertEquals(1000L, currentCompressionContextTokens(generated))
        assertNotNull(autoCompressionPlan(generated, config))
        assertEquals("short stable facts", next.compressedSummary)
        assertEquals(base.messageNodes.last().currentMessage.usage, next.messageNodes.first { it.id == base.messageNodes.last().id }.currentMessage.usage)
        assertNull(autoCompressionPlan(generated.copy(compressedSummary = "edited facts"), config))
        val sameSummary = generated.withCompressionResultIfBaseUnchanged(
            expectedSummary = generated.compressedSummary,
            expectedCompressedNodeIds = generated.activeCompressedMessageNodeIds,
            newSummary = generated.compressedSummary,
            nodeIdsToCompress = setOf(base.messageNodes.last().id),
            newAutoCompressConfig = config,
        )!!
        assertEquals(generated.compressedSummary, sameSummary.compressedSummary)
        assertTrue(sameSummary.activeCompressedMessageNodeIds.size > generated.activeCompressedMessageNodeIds.size)
        assertNull(autoCompressionPlan(sameSummary, config))

    }

    @Test
    fun `recovery remains available without enabling new compression`() {
        val base = conversation()
        val hidden = base.messageNodes.first().id
        val recovering = base.copy(compressedMessageNodeIds = setOf(hidden))
        val plan = autoCompressionPlan(recovering, config.copy(triggerTokens = null))
        assertNotNull(plan)
        assertEquals(false, plan?.compressVisibleNodes)
    }
}
