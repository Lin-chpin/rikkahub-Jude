package me.rerere.rikkahub.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskReplySource
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.withResponseUsage
import me.rerere.rikkahub.data.ai.compressionUsageContextVersion
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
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

    private val budget = CompressionContextBudget(
        targetKey = "test-model", modelContextTokens = 2000, autoCompressTriggerTokens = 1000,
        isAutoResolved = true, hasManualContextLength = false,
        showUnknownHintBadge = false, showManualContextField = false,
    )

    private fun plan(conversation: Conversation, config: AutoCompressConfig?) =
        autoCompressionPlan(conversation, config, budget)

    @Test
    fun pollingRepliesDoNotConsumeTheChatTokenOrRetainedTurnBudget() {
        val polling = List(20) {
            MessageNode.of(UIMessage.assistant("长发言".repeat(500)).copy(
                annotations = listOf(McpTaskReplySource("task", "demo")),
            ))
        }
        val small = conversation()
        val withReplies = small.copy(messageNodes = small.messageNodes + polling)
        assertEquals(currentCompressionContextTokens(small), currentCompressionContextTokens(withReplies))
        assertNull(plan(withReplies, config))
        val large = conversation(TokenUsage(promptTokens = 2000))
        val many = large.copy(messageNodes = large.messageNodes + polling)
        assertNull(plan(many, config.copy(keepRecentMessages = 2)))
        assertNull(midTurnCompressionPlan(many, config, budget, executedToolsInStep = emptyList()))
    }

    @Test
    fun `repaired tiny model compresses before reaching its actual capacity`() {
        val tiny = resolveCompressionContextBudget(
            me.rerere.rikkahub.data.datastore.Settings.dummy(),
            me.rerere.ai.provider.Model(modelId = "tiny", contextLength = 4_000),
        )
        assertNull(autoCompressionPlan(conversation(TokenUsage(promptTokens = 3_399)), config.copy(triggerTokens = null), tiny))
        assertEquals(true, autoCompressionPlan(conversation(TokenUsage(promptTokens = 3_400)), config.copy(triggerTokens = null), tiny)?.compressVisibleNodes)
    }

    @Test
    fun `budget threshold and retained count control triggering regardless of legacy switch`() {
        assertNull(plan(conversation(TokenUsage(promptTokens = 800, completionTokens = 199)), config))
        assertEquals(true, plan(conversation(TokenUsage(promptTokens = 800, completionTokens = 200)), config)?.compressVisibleNodes)
        assertNull(plan(conversation(TokenUsage(promptTokens = 2000)), config.copy(keepRecentMessages = 2)))
        assertEquals(true, plan(conversation(TokenUsage(promptTokens = 2000)), config.copy(enabled = false))?.compressVisibleNodes)
    }

    @Test
    fun `legacy config without threshold uses the resolved budget`() {
        val legacy = Json.decodeFromString<AutoCompressConfig>("""{"enabled":true,"keepRecentMessages":1}""")
        assertNull(legacy.triggerTokens)
        assertEquals(true, plan(conversation(TokenUsage(promptTokens = 5000)), legacy)?.compressVisibleNodes)
        assertEquals(true, plan(conversation(TokenUsage(promptTokens = 5000)), legacy.copy(triggerTokens = 0))?.compressVisibleNodes)
        assertEquals(1_000, plan(conversation(TokenUsage(promptTokens = 5000)), legacy.copy(triggerTokens = Int.MAX_VALUE))?.triggerTokens)
    }

    @Test
    fun `last tool request usage wins and aggregated total is ignored`() {
        val lastRequest = TokenUsage(promptTokens = 600, completionTokens = 100, totalTokens = 90_000)
        val previous = conversation(TokenUsage(promptTokens = 50_000))
        val last = previous.copy(messageNodes = previous.messageNodes +
            MessageNode.of(UIMessage.assistant("last").copy(usage = lastRequest)))
        assertEquals(700L, currentCompressionContextTokens(last))
        assertNull(plan(last, config))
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
        assertNull(plan(small, config))
        val big = small.copy(messageNodes = small.messageNodes + MessageNode.of(UIMessage.user("中".repeat(2000))))
        assertEquals(true, plan(big, config)?.compressVisibleNodes)
    }

    @Test
    fun `new messages after usage snapshot are included conservatively`() {
        val base = conversation(TokenUsage(promptTokens = 700, completionTokens = 100))
        val appended = base.copy(messageNodes = base.messageNodes + MessageNode.of(UIMessage.user("中".repeat(300))))
        assertEquals(1_000L, currentCompressionContextTokens(appended))
        assertNotNull(plan(appended, config))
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
        assertNull(plan(next, config))
        val usageMessage = UIMessage.assistant("fresh").withResponseUsage(
            TokenUsage(promptTokens = 800, completionTokens = 200),
            compressionUsageContextVersion(next.compressedSummary, next.activeCompressedMessageNodeIds),
        )
        val generated = next.copy(messageNodes = next.messageNodes + MessageNode.of(usageMessage))
        assertEquals(1000L, currentCompressionContextTokens(generated))
        assertNotNull(plan(generated, config))
        assertEquals("short stable facts", next.compressedSummary)
        assertEquals(base.messageNodes.last().currentMessage.usage, next.messageNodes.first { it.id == base.messageNodes.last().id }.currentMessage.usage)
        val cleaned = requireNotNull(generated.withCleanedSummary(generated, "edited facts"))
        assertTrue(currentCompressionContextTokens(cleaned) < 1000L)
        assertNull(plan(cleaned, config))
        // Clearing the summary invalidates retained usage without authorizing archived reads.
        val cleared = generated.copy(compressedSummary = null)
        assertTrue(currentCompressionContextTokens(cleared) < 1000L)
        assertNull(plan(cleared, config))
        val sameSummary = generated.withCompressionResultIfBaseUnchanged(
            expectedSummary = generated.compressedSummary,
            expectedCompressedNodeIds = generated.activeCompressedMessageNodeIds,
            newSummary = generated.compressedSummary,
            nodeIdsToCompress = setOf(base.messageNodes.last().id),
            newAutoCompressConfig = config,
        )!!
        assertEquals(generated.compressedSummary, sameSummary.compressedSummary)
        assertTrue(sameSummary.activeCompressedMessageNodeIds.size > generated.activeCompressedMessageNodeIds.size)
        assertNull(plan(sameSummary, config))

    }

    @Test
    fun `missing summary does not enable archived reads`() {
        val base = conversation()
        val hidden = base.messageNodes.first().id
        val recovering = base.copy(compressedMessageNodeIds = setOf(hidden))
        val plan = plan(recovering, config.copy(triggerTokens = null))
        assertNull(plan)
    }

    @Test
    fun `missing or invalid saved keep count defaults to 32 messages`() {
        fun history(count: Int) = Conversation(
            assistantId = Uuid.random(),
            messageNodes = List(count - 1) { MessageNode.of(UIMessage.user("old")) } +
                MessageNode.of(UIMessage.assistant("reply").copy(usage = TokenUsage(promptTokens = 2000))),
        )
        assertNull(plan(history(32), null))
        val expected = AutoCompressionPlan(32, true, 2_000, 1_000)
        assertEquals(expected, plan(history(33), null))
        assertEquals(expected, plan(history(33), config.copy(keepRecentMessages = 0)))
        assertEquals(expected, plan(history(33), config.copy(keepRecentMessages = -1)))
    }

    @Test
    fun `smaller chat window takes precedence over the compression model budget`() {
        val largeBudget = budget.copy(autoCompressTriggerTokens = 108_800)
        val chatTrigger = chatModelSafetyTriggerTokens(me.rerere.ai.provider.Model(contextLength = 32_000))
        assertEquals(16_000, chatTrigger)
        val defaultTrigger = config.copy(triggerTokens = null)
        assertNull(autoCompressionPlan(conversation(TokenUsage(promptTokens = 15_999)), defaultTrigger, largeBudget, chatTrigger))
        assertEquals(true, autoCompressionPlan(conversation(TokenUsage(promptTokens = 16_000)), defaultTrigger, largeBudget, chatTrigger)?.compressVisibleNodes)
        assertNull(autoCompressionPlan(conversation(TokenUsage(promptTokens = 16_000)), defaultTrigger, largeBudget))
        assertEquals(1_000, effectiveAutoCompressionTriggerTokens(largeBudget, 200_000, config))
        assertEquals(200_000, effectiveAutoCompressionTriggerTokens(largeBudget, 200_000))
    }

    @Test
    fun `large model honors valid triggers and protects older settings after switching models`() {
        val millionBudget = budget.copy(modelContextTokens = 1_000_000, autoCompressTriggerTokens = 850_000)
        assertEquals(850_000, effectiveAutoCompressionTriggerTokens(millionBudget, 850_000, null))
        assertEquals(850_000, effectiveAutoCompressionTriggerTokens(millionBudget, 850_000, AutoCompressConfig(triggerTokens = null)))
        assertNull(autoCompressionPlan(conversation(TokenUsage(promptTokens = 849_999)), AutoCompressConfig(keepRecentMessages = 1), millionBudget, 850_000))
        assertEquals(true, autoCompressionPlan(conversation(TokenUsage(promptTokens = 850_000)), AutoCompressConfig(keepRecentMessages = 1), millionBudget, 850_000)?.compressVisibleNodes)

        val custom200k = AutoCompressConfig(keepRecentMessages = 1, triggerTokens = 200_000)
        assertEquals(200_000, effectiveAutoCompressionTriggerTokens(millionBudget, 850_000, custom200k))
        assertNull(autoCompressionPlan(conversation(TokenUsage(promptTokens = 199_999)), custom200k, millionBudget, 850_000))
        assertEquals(true, autoCompressionPlan(conversation(TokenUsage(promptTokens = 200_000)), custom200k, millionBudget, 850_000)?.compressVisibleNodes)

        val custom950k = AutoCompressConfig(keepRecentMessages = 1, triggerTokens = 950_000)
        assertEquals(850_000, effectiveAutoCompressionTriggerTokens(millionBudget, 850_000, custom950k))
        assertEquals(48_000, effectiveAutoCompressionTriggerTokens(millionBudget, 48_000, custom200k))
    }

    @Test
    fun `only the chat window limits a custom threshold when summarizer is smaller`() {
        val small = budget.copy(modelContextTokens = 128_000, autoCompressTriggerTokens = 108_800)
        val custom = config.copy(triggerTokens = 200_000)
        for (usage in listOf(108_800, 128_000, 199_999)) {
            assertNull(autoCompressionPlan(conversation(TokenUsage(promptTokens = usage)), custom, small, 850_000))
        }
        assertEquals(AutoCompressionPlan(1, true, 200_000, 200_000),
            autoCompressionPlan(conversation(TokenUsage(promptTokens = 200_000)), custom, small, 850_000))
        assertEquals(48_000, autoCompressionPlan(conversation(TokenUsage(promptTokens = 48_000)), custom, small, 48_000)?.triggerTokens)
        assertEquals(850_000, effectiveAutoCompressionTriggerTokens(small, 850_000))
        assertEquals(108_800, effectiveAutoCompressionTriggerTokens(small, null))
    }

    @Test
    fun `chat window warning does not silently change a saved trigger`() {
        assertFalse(compressionTriggerExceedsChatWindow(null, 128_000))
        assertFalse(compressionTriggerExceedsChatWindow(200_000, null))
        assertFalse(compressionTriggerExceedsChatWindow(108_800, 128_000))
        assertTrue(compressionTriggerExceedsChatWindow(108_801, 128_000))
        assertTrue(compressionTriggerExceedsChatWindow(128_000, 128_000))
        assertTrue(compressionTriggerExceedsChatWindow(200_000, 128_000))
        assertFalse(compressionTriggerExceedsChatWindow(0, 128_000))
    }

    @Test
    fun `fallback estimation excludes historical reasoning and part metadata bloat`() {
        val signatureMetadata = buildJsonObject {
            put("thoughtSignature", "sig".repeat(10_000))
        }
        val assistantWithReasoningAndMetadata = UIMessage.assistant("").copy(
            parts = listOf(
                UIMessagePart.Reasoning("思考".repeat(15_000), metadata = signatureMetadata),
                UIMessagePart.Text("简短回复", metadata = signatureMetadata),
                UIMessagePart.Tool(
                    toolCallId = "call_1",
                    toolName = "search",
                    input = """{"q":"test"}""",
                    output = listOf(UIMessagePart.Text("结果", metadata = signatureMetadata)),
                    metadata = signatureMetadata,
                ),
            ),
        )
        val conv = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(
                MessageNode.of(UIMessage.user("你好")),
                MessageNode.of(assistantWithReasoningAndMetadata),
            ),
            compressedSummary = "摘要",
        )
        val estimated = currentCompressionContextTokens(conv)
        assertTrue("Expected compact estimate without reasoning/metadata bloat, got $estimated", estimated < 100L)
    }

    @Test
    fun `fallback estimation includes static prompt and tool overhead without double counting real usage`() {
        val convWithoutUsage = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode.of(UIMessage.user("你好"))),
            compressedSummary = "摘要",
        )
        val baseEstimate = currentCompressionContextTokens(convWithoutUsage)
        val assistant = Assistant(
            systemPrompt = "系统设定".repeat(200),
            webSearchEnabled = true,
            enableMemory = true,
            enableEmergentMemory = true,
        )
        val overhead = estimateStaticContextOverheadTokens(Settings(assistants = listOf(assistant)), assistant, convWithoutUsage)
        assertTrue("Expected positive static overhead, got $overhead", overhead > 1000L)
        val disabled = assistant.copy(enableMemory = false, enableEmergentMemory = false)
        val custom = assistant.copy(allowConversationSystemPrompt = true)
        assertEquals(overhead, estimateStaticContextOverheadTokens(Settings(assistants = listOf(custom)), custom, convWithoutUsage.copy(customSystemPrompt = null)))
        assertEquals(overhead, estimateStaticContextOverheadTokens(Settings(assistants = listOf(disabled)), disabled, convWithoutUsage))
        assertEquals(baseEstimate + overhead, currentCompressionContextTokens(convWithoutUsage, overhead))

        val version = compressionUsageContextVersion(convWithoutUsage.compressedSummary, convWithoutUsage.activeCompressedMessageNodeIds)
        val convWithUsage = convWithoutUsage.copy(
            messageNodes = convWithoutUsage.messageNodes + MessageNode.of(
                UIMessage.assistant("好的").copy(
                    usage = TokenUsage(promptTokens = 26_000, completionTokens = 200, promptTokensReported = true, contextVersion = version),
                ),
            ),
        )
        assertEquals(26_200L, currentCompressionContextTokens(convWithUsage, overhead))
    }
}
