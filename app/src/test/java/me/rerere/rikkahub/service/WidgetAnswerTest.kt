package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetAnswerTest {
    private val model = Model(
        modelId = "widget",
        tools = setOf(BuiltInTools.Search),
        customBodies = listOf(CustomBody("messages", JsonPrimitive("private"))),
    )
    private val global = Model(modelId = "global")
    private val provider = ProviderSetting.OpenAI(models = listOf(model, global))
    private val settings = Settings(providers = listOf(provider), chatModelId = global.id)
    private val assistant = Assistant(chatModelId = model.id, systemPrompt = "private")
    private val reasoning = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Reasoning("hidden")))

    @Test
    fun streamIsColdAndOnlySendsTheWidgetPrompt() = runBlocking {
        var calls = 0
        val answers = widgetAnswer(settings, assistant, "question") {
            calls++
            object : StubProvider() {
                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<MessageChunk> {
                    assertEquals(MessageRole.USER, messages.single().role)
                    assertEquals("question", messages.single().toText())
                    assertEquals(model.id, params.model.id)
                    assertTrue(params.tools.isEmpty() && params.model.tools.isEmpty())
                    assertTrue(params.model.customBodies.isEmpty() && params.customBody.isEmpty())
                    assertTrue(params.suppressContentLogs)
                    assertEquals(512, params.maxTokens)
                    return flowOf(chunk(reasoning), chunk(UIMessage.assistant("A")), chunk(UIMessage.assistant(" B")))
                }
            }
        }
        assertEquals(0, calls)
        assertEquals(listOf("A", "A B"), answers.toList())
        assertEquals(1, calls)
    }

    @Test
    fun nonStreamingUsesTheGlobalFallbackOnce() = runBlocking {
        val answers = widgetAnswer(settings, Assistant(streamOutput = false), "question") {
            object : StubProvider() {
                override suspend fun generateText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): MessageChunk {
                    assertEquals(global.id, params.model.id)
                    return chunk(null, UIMessage.assistant("done"))
                }
            }
        }
        assertEquals(listOf("done"), answers.toList())
    }

    @Test
    fun collectingFirstAnswerStopsTheProvider() = runBlocking {
        var stopped = false
        val answers = widgetAnswer(settings, assistant, "question") {
            StubProvider(flow {
                try {
                    emit(chunk(UIMessage.assistant("A")))
                    error("Provider continued after cancellation")
                } finally {
                    stopped = true
                }
            })
        }
        assertEquals("A", answers.first())
        assertTrue(stopped)
    }

    @Test
    fun rejectsEmptyAnswersAndInvalidQuestions() = runBlocking {
        val empty = widgetAnswer(settings, assistant, "question") {
            StubProvider(flowOf(chunk(reasoning), chunk(UIMessage.assistant(" "))))
        }
        assertTrue(runCatching { empty.toList() }.exceptionOrNull() is IllegalStateException)
        for (question in listOf(" ", "a".repeat(4097))) {
            val answers = widgetAnswer(settings, assistant, question) { error("Unexpected request") }
            assertTrue(runCatching { answers.toList() }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    private fun chunk(delta: UIMessage?, message: UIMessage? = null) =
        MessageChunk("id", "model", listOf(UIMessageChoice(0, delta, message, null)))

    private open class StubProvider(private val chunks: Flow<MessageChunk>? = null) : Provider<ProviderSetting> {
        override suspend fun streamText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<MessageChunk> = checkNotNull(chunks)

        override suspend fun generateText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): MessageChunk = error("Unexpected non-streaming call")

        override suspend fun listModels(providerSetting: ProviderSetting) = error("Unexpected model lookup")

        override suspend fun generateImage(providerSetting: ProviderSetting, params: ImageGenerationParams) =
            error("Unexpected image generation")
    }
}
