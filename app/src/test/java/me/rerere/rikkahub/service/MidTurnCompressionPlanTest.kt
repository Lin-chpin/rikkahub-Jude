package me.rerere.rikkahub.service

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class MidTurnCompressionPlanTest {
    private val budget = CompressionContextBudget("test", 10_000, 8_500, true, false, false, false)
    private val config = AutoCompressConfig(keepRecentMessages = 2)
    private fun history(outputSize: Int, usage: TokenUsage? = TokenUsage(promptTokens = 8_000)): Pair<Conversation, UIMessagePart.Tool> {
        val tool = UIMessagePart.Tool("call", "search", "{}", listOf(UIMessagePart.Text("中".repeat(outputSize))))
        return Conversation(assistantId = Uuid.random(), messageNodes = listOf(
            MessageNode.of(UIMessage.user("old")), MessageNode.of(UIMessage.assistant("old answer")),
            MessageNode.of(UIMessage.user("current")), MessageNode.of(UIMessage.assistant("").copy(parts = listOf(tool), usage = usage)),
        )) to tool
    }

    @Test fun completedToolOutputInTheUsageMessageCrossesTheThreshold() {
        val (conversation, tool) = history(800)
        assertEquals(8_000L, currentCompressionContextTokens(conversation))
        assertEquals(AutoCompressionPlan(2, true, 8_536, 8_500), midTurnCompressionPlan(conversation, config, budget, executedToolsInStep = listOf(tool)))
    }

    @Test fun currentTurnAloneIsNeverCompressed() {
        val (conversation, tool) = history(30_000)
        assertNull(midTurnCompressionPlan(conversation.copy(messageNodes = conversation.messageNodes.takeLast(2)), config, budget, executedToolsInStep = listOf(tool)))
    }

    @Test fun emergencyUsesTheActualSmallerChatWindow() {
        val (conversation, tool) = history(2_400)
        assertEquals(AutoCompressionPlan(2, true, 9_602, 8_500), midTurnCompressionPlan(
            conversation, config.copy(keepRecentMessages = 32), budget.copy(modelContextTokens = 100_000),
            chatModelSafetyTriggerTokens = 8_500, chatModelWindowTokens = 10_000, executedToolsInStep = listOf(tool),
        ))
        assertNull(midTurnCompressionPlan(conversation, config.copy(keepRecentMessages = 32), budget.copy(modelContextTokens = 100_000),
            chatModelSafetyTriggerTokens = 8_500, chatModelWindowTokens = 20_000, executedToolsInStep = listOf(tool)))
    }

    @Test fun fallbackAlreadyIncludesOutputsAndDoesNotCountThemTwice() {
        val (conversation, tool) = history(5_000, usage = null)
        val estimate = currentCompressionContextTokens(conversation)
        assertTrue(estimate < 8_500)
        assertNull(midTurnCompressionPlan(conversation, config, budget, executedToolsInStep = listOf(tool)))
        val staleUsage = conversation.copy(compressedSummary = "new summary", messageNodes = conversation.messageNodes.map { node ->
            if (node == conversation.messageNodes.last()) node.copy(messages = listOf(node.currentMessage.copy(usage = TokenUsage(promptTokens = 90_000)))) else node
        })
        assertNull(midTurnCompressionPlan(staleUsage, config, budget, executedToolsInStep = listOf(tool)))
    }

    @Test fun configuredSingleMessageRetentionStillKeepsAtLeastTwoNodes() {
        val (conversation, tool) = history(800)
        assertEquals(2, midTurnCompressionPlan(conversation, config.copy(keepRecentMessages = 1), budget, executedToolsInStep = listOf(tool))?.keepRecentMessages)
    }

    @Test fun largeModelMidTurnUsesResolvedCapacityOrCustomTrigger() {
        val million = budget.copy(modelContextTokens = 1_000_000, autoCompressTriggerTokens = 850_000)
        // tool name "search" adds 2 estimated tokens when prompt usage snapshot is present.
        val (belowDefault, tool1) = history(0, usage = TokenUsage(promptTokens = 849_997))
        assertNull(midTurnCompressionPlan(belowDefault, config, million, executedToolsInStep = listOf(tool1)))
        val (atDefault, tool2) = history(0, usage = TokenUsage(promptTokens = 849_998))
        val expected = AutoCompressionPlan(2, true, 850_000, 850_000)
        assertEquals(expected, midTurnCompressionPlan(atDefault, config, million, executedToolsInStep = listOf(tool2)))
        assertEquals(expected, midTurnCompressionPlan(atDefault, config.copy(triggerTokens = 950_000), million, executedToolsInStep = listOf(tool2)))
    }
    @Test fun explicitTriggerIsHonoredBeforeToolEmergencyChecks() {
        val custom = config.copy(triggerTokens = 200_000)
        val small = budget.copy(modelContextTokens = 128_000, autoCompressTriggerTokens = 108_800)
        val (below, tool) = history(0, usage = TokenUsage(promptTokens = 47_997))
        assertNull(midTurnCompressionPlan(below, custom, small,
            chatModelSafetyTriggerTokens = 48_000, chatModelWindowTokens = 64_000,
            executedToolsInStep = listOf(tool)))
        val (atTrigger, nextTool) = history(0, usage = TokenUsage(promptTokens = 47_998))
        assertEquals(AutoCompressionPlan(2, true, 48_000, 48_000), midTurnCompressionPlan(atTrigger, custom, small,
            chatModelSafetyTriggerTokens = 48_000, chatModelWindowTokens = 64_000,
            executedToolsInStep = listOf(nextTool)))
    }

}
