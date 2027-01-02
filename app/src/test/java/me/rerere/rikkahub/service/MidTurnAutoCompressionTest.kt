package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.generationStepContextMessages
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.messagesForGeneration
import org.junit.Assert.*
import org.junit.Test

class MidTurnAutoCompressionTest {
    @Test fun largeMixedToolResultOnlyTriggersAtTheSavedThreshold() = runBlocking {
        val large = model.copy(contextLength = 272_000)
        val configured = assistant.copy(
            allowConversationSystemPrompt = false,
            autoCompressConfig = AutoCompressConfig(triggerTokens = 150_000, keepRecentMessages = 2),
        )
        val text = """{"data":"${"a".repeat(147_589)}"}""" + "中".repeat(20_400)
        assertEquals(168_000, text.length)
        val largeTool = tool.copy(output = listOf(UIMessagePart.Text(text)))
        val cost = estimateToolOutputsTokens(listOf(largeTool))
        assertEquals(46_402L, cost)
        for (usage in listOf(99_500, 103_597, 103_598)) {
            val fixture = Fixture(configured, old + user)
            val step = reply.copy(parts = listOf(largeTool), usage = TokenUsage(promptTokens = usage))
            coordinator(fixture, chatModel = large).afterToolsStep(0, old + user + step, listOf(largeTool))
            assertEquals(if (usage + cost >= 150_000L) 1 else 0, fixture.compressed)
        }
    }

    private val model = Model(modelId = "test", contextLength = 10_000)
    private val assistant = Assistant(chatModelId = model.id, autoCompressConfig = AutoCompressConfig(keepRecentMessages = 2))
    private val settings = Settings(providers = listOf(ProviderSetting.OpenAI(models = listOf(model))))
    private val old = listOf(UIMessage.user("old"), UIMessage.assistant("old answer"))
    private val user = UIMessage.user("current request")
    private val tool = UIMessagePart.Tool("search-1", "search", "{}", listOf(UIMessagePart.Text("中".repeat(2_000))))
    private val reply = UIMessage.assistant("").copy(parts = listOf(tool), usage = TokenUsage(promptTokens = 9_000))

    private class Fixture(val assistant: Assistant, initial: List<UIMessage>) {
        var conversation = Conversation(assistantId = assistant.id, messageNodes = initial.map(MessageNode::of))
        val projection = ConversationStreamProjection()
        var persisted = 0
        var compressed = 0
        var failure: Throwable? = null
        var lastProtected = 0
        val failures = mutableListOf<Throwable>()
    }

    private fun coordinator(
        fixture: Fixture, initial: List<UIMessage> = fixture.conversation.messagesForGeneration(), chatModel: Model = model,
    ) = MidTurnAutoCompression(
        settings.copy(providers = listOf(ProviderSetting.OpenAI(models = listOf(chatModel)))), fixture.assistant, initial,
        publish = { fixture.conversation = fixture.projection.publish(fixture.conversation, it, System.nanoTime(), force = true) },
        currentConversation = { fixture.conversation }, persist = { fixture.persisted++ },
        compress = { plan, _, protected ->
            fixture.compressed++
            fixture.lastProtected = protected
            fixture.failure?.let { Result.failure(it) } ?: run {
                val before = fixture.conversation
                val candidates = before.compressionCandidates(before.visibleMessageNodes, plan.keepRecentMessages, true)
                fixture.conversation = requireNotNull(before.withCompressionResultIfBaseUnchanged(
                    before.compressedSummary, before.activeCompressedMessageNodeIds, "compressed earlier history",
                    candidates.mapTo(mutableSetOf()) { it.id }, null,
                ))
                Result.success(Unit)
            }
        }, onFailure = fixture.failures::add,
    )

    @Test fun preservesTheEntireCurrentTurnAndDoesNotDuplicateItsEarlierToolSteps() = runBlocking {
        val initial = old + user
        val fixture = Fixture(assistant, initial)
        val coordinator = coordinator(fixture)
        val secondTool = tool.copy(toolCallId = "search-2")
        val secondReply = reply.copy(id = kotlin.uuid.Uuid.random(), parts = listOf(secondTool))
        // A provider may create a distinct assistant node on every tool step.
        fixture.conversation = fixture.projection.publish(fixture.conversation, initial + reply, 1, force = true)
        val fullMessages = initial + reply + secondReply
        val refresh = requireNotNull(coordinator.afterToolsStep(0, fullMessages, listOf(secondTool)))

        assertEquals(1, fixture.persisted)
        assertEquals(3, fixture.lastProtected)
        assertEquals(listOf(user), refresh.stablePrefix)
        assertEquals(listOf(user, reply, secondReply), generationStepContextMessages(refresh.stablePrefix, initial.size, fullMessages))
        assertEquals(listOf(user, reply, secondReply), fixture.conversation.messagesForGeneration())
        assertEquals(old, fixture.conversation.messageNodes.take(2).map { it.currentMessage })
        assertEquals(5, fixture.conversation.messageNodes.size)
    }

    @Test fun failureContinuesAndTheSameReplyIsNotRetried() = runBlocking {
        val fixture = Fixture(assistant, old + user)
        fixture.failure = IllegalStateException("compression failed")
        val coordinator = coordinator(fixture)
        assertNull(coordinator.afterToolsStep(0, old + user + reply, listOf(tool)))
        assertNull(coordinator.afterToolsStep(1, old + user + reply, listOf(tool)))
        assertEquals(1, fixture.compressed)
        assertEquals(1, fixture.failures.size)
        assertEquals(listOf(tool), fixture.conversation.messagesForGeneration().last().getTools())
    }

    @Test fun cancellationPropagatesInsteadOfContinuingTheNextModelRequest() = runBlocking {
        val fixture = Fixture(assistant, old + user)
        fixture.failure = CancellationException("stop")
        val failure = runCatching { coordinator(fixture).afterToolsStep(0, old + user + reply, listOf(tool)) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals("stop", failure?.message)
        assertTrue(fixture.failures.isEmpty())
    }

    @Test fun retriggerOnTheNextSingleStepDisablesFurtherCompression() = runBlocking {
        val fixture = Fixture(assistant, old + user)
        val coordinator = coordinator(fixture)
        assertNotNull(coordinator.afterToolsStep(0, old + user + reply, listOf(tool)))
        val hugeTool = tool.copy(output = listOf(UIMessagePart.Text("中".repeat(30_000))))
        val nextReply = reply.copy(parts = listOf(hugeTool), usage = null)
        assertNull(coordinator.afterToolsStep(1, old + user + nextReply, listOf(hugeTool)))
        assertNull(coordinator.afterToolsStep(2, old + user + nextReply, listOf(hugeTool)))
        assertEquals(1, fixture.compressed)
    }

    @Test fun pendingToolsSkipCompression() = runBlocking {
        val fixture = Fixture(assistant, old + user)
        val waiting = reply.copy(parts = listOf(tool.copy(output = emptyList(), approvalState = ToolApprovalState.Pending)))
        assertNull(coordinator(fixture).afterToolsStep(0, old + user + waiting, emptyList()))
        assertEquals(0, fixture.compressed)
    }

    @Test fun regenerationOnlyChecksTheTailAssistantOrTheTruncatedUserRequest() {
        val fixture = Fixture(assistant, old + user + reply)
        assertFalse(shouldAutoCompressBeforeRegeneration(fixture.conversation, old.last()))
        assertTrue(shouldAutoCompressBeforeRegeneration(fixture.conversation, reply))
        assertTrue(shouldAutoCompressBeforeRegeneration(fixture.conversation, user))
    }
}
