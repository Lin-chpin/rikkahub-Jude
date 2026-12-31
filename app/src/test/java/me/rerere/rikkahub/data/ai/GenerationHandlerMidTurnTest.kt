package me.rerere.rikkahub.data.ai

import android.content.ContextWrapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ImageGenerationResult
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolCatalog
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.*
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Proxy

class GenerationHandlerMidTurnTest {
    private val user = UIMessage.user("current question")
    private val initial = listOf(UIMessage.user("old question"), UIMessage.assistant("old answer"), user)
    private val call = UIMessagePart.Tool("call-1", "search", "{}")
    private val output = listOf(UIMessagePart.Text("complete original tool result"))
    private val model = Model(modelId = "test")

    @Test fun heartbeatPreservesFullHistoryWhenAppendingTheWakePrompt() = runBlocking {
        val provider = FakeProvider(call)
        val assistant = Assistant(
            enableMemory = false, streamOutput = false,
        )
        val request = initial.dropLast(1) + UIMessage.user("heartbeat")
        handler(provider).generateText(
            settings = Settings(), model = model, messages = request,
            assistant = assistant, requestSource = "Heartbeat",
            providerOverride = ProviderSetting.OpenAI(), maxSteps = 3,
            tools = listOf(Tool("search", "test search", execute = { output })),
        ).toList()

        assertEquals(2, provider.requests.size)
        for (step in provider.requests) {
            assertEquals(request, step.filter { it.role != MessageRole.SYSTEM }.take(request.size))
        }
    }

    @Test fun nextRequestUsesRefreshedSummaryAndPrefixWithoutRerunningTheTool() = runBlocking {
        for (stream in listOf(false, true)) {
            val provider = FakeProvider(call)
            var executions = 0
            var hooks = 0
            val events = handler(provider).generateText(
                settings = Settings(), model = model, messages = initial,
                assistant = Assistant(enableMemory = false, streamOutput = stream),
                providerOverride = ProviderSetting.OpenAI(), maxSteps = 3,
                tools = listOf(Tool("search", "test search", execute = { executions++; output })),
                conversationContextSummary = "old summary",
                voiceCallSummaryPrompt = "archived call",
                mcpTaskSummaryPrompt = "previous ledger",
                runtimeUserContextPrompt = "stable tail",
                runtimeStateSystemPrompt = "other runtime state",
                onAfterToolsStep = { step, messages, tools ->
                    hooks++
                    assertEquals(0, step)
                    assertEquals(output, tools.single().output)
                    assertEquals(output, messages.last().getTools().single().output)
                    MidTurnCompressionRefresh(
                        listOf(user), "new compressed summary", "new-version", mcpTaskSummaryPrompt = "updated ledger",
                    )
                },
            ).toList()

            assertEquals(2, provider.requests.size)
            assertEquals(1, executions)
            assertEquals(1, hooks)
            assertTrue(provider.requests.first().any { it.toText().contains("archived call") })
            val next = provider.requests[1]
            assertFalse(next.any { it.toText().contains("archived call") })
            assertTrue(next.any { it.toText().contains("other runtime state") })
            assertTrue(next.first().toText().contains("new compressed summary"))
            assertFalse(next.any { it.toText().contains("old summary") || it.toText() == "old question" })
            for ((request, expected) in provider.requests.zip(listOf("previous ledger", "updated ledger"))) {
                val tail = request.last { it.role == MessageRole.USER }
                assertTrue(tail.toText().contains(expected))
                assertTrue(tail.toText().contains("stable tail"))
                assertTrue(request.none { it.role == MessageRole.SYSTEM && it.toText().contains("ledger") })
            }
            assertFalse(next.any { it.toText().contains("previous ledger") })
            assertTrue(next.first { it.role == MessageRole.USER }.toText().contains(user.toText()))
            val continuedTool = next.flatMap { it.getTools() }.single()
            assertEquals(call.toolCallId, continuedTool.toolCallId)
            assertEquals(call.input, continuedTool.input)
            assertEquals(output, continuedTool.output)
            val finalMessage = (events.last() as GenerationChunk.Messages).messages.last()
            assertTrue(finalMessage.toText().contains("final answer"))
            assertEquals("new-version", finalMessage.usage?.contextVersion)
        }
    }

    @Test fun sentinelFilteringDoesNotMoveDepthAnchorOnToolContinuation() = runBlocking {
        val provider = FakeProvider(call)
        val sentinel = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool("old", "sentinel_observe", "{}", output)),
        )
        val entry = PromptInjection.RegexInjection(
            constantActive = true, position = InjectionPosition.AT_DEPTH, injectDepth = 2,
            content = "anchor", preserveRole = true, role = MessageRole.SYSTEM,
        )
        val book = Lorebook(entries = listOf(entry))
        handler(provider).generateText(
            settings = Settings(lorebooks = listOf(book)), model = model,
            messages = listOf(sentinel) + initial, requestSource = "Normal",
            assistant = Assistant(
                enableMemory = false, streamOutput = false,
                lorebookIds = setOf(book.id),
            ),
            inputTransformers = listOf(PromptInjectionTransformer),
            providerOverride = ProviderSetting.OpenAI(), maxSteps = 3,
            tools = listOf(Tool("search", "test search", execute = { output })),
        ).toList()

        assertEquals(2, provider.requests.size)
        for (request in provider.requests) {
            assertFalse(request.contains(sentinel))
            val anchor = request.indexOfFirst { it.toText() == "anchor" }
            assertTrue(anchor >= 0)
            assertEquals("old answer", request[anchor + 1].toText())
        }
        assertEquals(output, provider.requests.last().last().getTools().single().output)
    }

    @Test fun nullRefreshContinuesWithOriginalContextAndDoesNotRepeatTools() = runBlocking {
        val provider = FakeProvider(call)
        var executions = 0
        handler(provider).generateText(
            settings = Settings(), model = model, messages = initial,
            assistant = Assistant(enableMemory = false, streamOutput = false),
            providerOverride = ProviderSetting.OpenAI(), maxSteps = 3,
            tools = listOf(Tool("search", "test search", execute = { executions++; output })),
            onAfterToolsStep = { _, _, _ -> null },
        ).toList()
        assertEquals(2, provider.requests.size)
        assertEquals(1, executions)
        assertTrue(provider.requests[1].contains(initial.first()))
        assertEquals(output, provider.requests[1].last().getTools().single().output)
    }

    @Test fun pendingApprovalAndFinalAllowedStepNeverCallTheRefreshHook() = runBlocking {
        for (needsApproval in listOf(false, true)) {
            val provider = FakeProvider(call)
            var hooks = 0
            var executions = 0
            handler(provider).generateText(
                settings = Settings(), model = model, messages = initial,
                assistant = Assistant(enableMemory = false, streamOutput = false),
                providerOverride = ProviderSetting.OpenAI(), maxSteps = if (needsApproval) 3 else 1,
                tools = listOf(Tool("search", "test", needsApproval = needsApproval, execute = { executions++; output })),
                onAfterToolsStep = { _, _, _ -> hooks++; error("No safe continuation") },
            ).toList()
            assertEquals(0, hooks)
            assertEquals(if (needsApproval) 0 else 1, executions)
            assertEquals(1, provider.requests.size)
        }
    }

    @Test fun stoppingInsideCompressionPreventsTheNextProviderRequest() = runBlocking {
        val provider = FakeProvider(call)
        val failure = runCatching {
            handler(provider).generateText(
                settings = Settings(), model = model, messages = initial,
                assistant = Assistant(enableMemory = false, streamOutput = false),
                providerOverride = ProviderSetting.OpenAI(), maxSteps = 3,
                tools = listOf(Tool("search", "test", execute = { output })),
                onAfterToolsStep = { _, _, _ -> throw CancellationException("stopped") },
            ).toList()
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(1, provider.requests.size)
    }

    private class FakeProvider(private val call: UIMessagePart.Tool) : Provider<ProviderSetting> {
        val requests = mutableListOf<List<UIMessage>>()
        override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
        override suspend fun generateImage(providerSetting: ProviderSetting, params: ImageGenerationParams): ImageGenerationResult = error("Unexpected image request")
        override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<MessageChunk> = flow {
            emit(generateText(providerSetting, messages, params))
        }
        override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): MessageChunk {
            requests += messages
            val parts = if (requests.size == 1) listOf(call) else listOf(UIMessagePart.Text("final answer"))
            return MessageChunk("step-${requests.size}", "test", listOf(UIMessageChoice(0, null, UIMessage(role = MessageRole.ASSISTANT, parts = parts), "stop")), TokenUsage(promptTokens = 100))
        }
    }

    private fun handler(provider: Provider<ProviderSetting>): GenerationHandler {
        val manager = unused(ProviderManager::class.java)
        ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible = true }
            .set(manager, mutableMapOf("openai" to provider))
        val dao = Proxy.newProxyInstance(MemoryDAO::class.java.classLoader, arrayOf(MemoryDAO::class.java)) { _, method, _ ->
            error("Memory is disabled; unexpected DAO access: ${method.name}")
        } as MemoryDAO
        // Normal requests read tool rankings. Seed an empty cache to avoid Android preferences.
        return GenerationHandler(
            unused(ContextWrapper::class.java), manager, Json, MemoryRepository(dao),
            unused(ConversationRepository::class.java), AILoggingManager(), ToolCatalog(),
        )
    }

    // These tests disable memory, image OCR and persistence, and never invoke tool search.
    // Generation, provider dispatch, tool execution and refresh run unchanged.
    // No Android method defaults are enabled: an accidental access still fails the test immediately.
    private fun <T> unused(type: Class<T>): T {
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
        return type.cast(unsafe.allocateInstance(type))
    }
}
