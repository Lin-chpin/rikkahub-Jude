package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.usesGptChatPrefix
import me.rerere.ai.ui.SYSTEM_PROMPT_DYNAMIC_SECTION
import me.rerere.ai.ui.SYSTEM_PROMPT_SECTION_METADATA_KEY
import me.rerere.ai.ui.SYSTEM_PROMPT_STABLE_SECTION
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GptCacheLayoutTest {
    private val api = ResponseAPI(OkHttpClient())
    private val relay = ProviderSetting.OpenAI(baseUrl = "https://relay.example/v1", useResponseApi = true)
    private val subscription = ProviderSetting.OpenAI(
        baseUrl = "https://chatgpt.com/backend-api/codex",
        authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
        useResponseApi = true,
    )
    private fun section(value: String, type: String) = UIMessagePart.Text(value, metadata = buildJsonObject {
        put(SYSTEM_PROMPT_SECTION_METADATA_KEY, type)
    })

    private fun request(
        provider: ProviderSetting.OpenAI,
        id: String,
        context: String,
        tail: List<UIMessage> = emptyList(),
        overrides: List<CustomBody> = emptyList(),
    ) = api.buildRequestBody(
        providerSetting = provider,
        messages = listOf(
            UIMessage(role = MessageRole.SYSTEM, parts = listOf(
                section("persona", SYSTEM_PROMPT_STABLE_SECTION),
                section(context, SYSTEM_PROMPT_DYNAMIC_SECTION),
            )),
            UIMessage.user("question"),
        ) + tail,
        params = TextGenerationParams(
            model = Model(modelId = id),
            customHeaders = listOf(CustomHeader("session-id", "chat-a")),
            customBody = overrides,
            useGptChatPrefix = usesGptChatPrefix(id, overrides, responses = true),
        ),
        stream = true,
    )

    @Test fun changingRuntimeInstructionsOnlyAppendsHistoryAcrossChannelsAndTools() {
        val tool = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Tool("call_1", "lookup", "{}", output = listOf(UIMessagePart.Text("result"))),
        ))
        for ((provider, id) in listOf(
            subscription to "gpt-6.3-astra",
            ProviderSetting.OpenAI(useResponseApi = true) to "gpt-6.2",
            relay to "openai/gpt-6.10-astra",
        )) {
            val first = request(provider, id, "state A")
            val second = request(provider, id, "state B", listOf(tool))
            val third = request(provider, id, "state C", listOf(tool, UIMessage.assistant("answer"), UIMessage.user("more")))
            val initial = first.getValue("input").jsonArray
            val continued = second.getValue("input").jsonArray
            assertEquals("developer", initial.first().jsonObject["role"]?.jsonPrimitive?.content)
            assertEquals("persona", initial.first().jsonObject["content"]?.jsonPrimitive?.content)
            assertEquals("question", initial.last().jsonObject["content"]?.jsonPrimitive?.content)
            assertEquals("state B", second["instructions"]?.jsonPrimitive?.content)
            assertEquals(initial, continued.take(initial.size))
            assertEquals(continued, third.getValue("input").jsonArray.take(continued.size))
            assertEquals(listOf("function_call", "function_call_output"),
                continued.takeLast(2).map { it.jsonObject["type"]?.jsonPrimitive?.content })
            assertEquals("result", continued.last().jsonObject["output"]?.jsonPrimitive?.content)
            assertEquals(if (provider == subscription) JsonPrimitive("chat-a") else null, first["prompt_cache_key"])
            assertFalse(first.toString().contains("prompt_cache_breakpoint"))
        }
    }

    @Test fun finalCustomModelWinsAndExplicitLayoutsStayInControl() {
        fun model(id: String) = CustomBody("model", JsonPrimitive(id))
        val overrides = listOf(model("gpt-6.3"), model("gpt-6.1"))
        val prior = request(relay, "gpt-6.3", "state", overrides = overrides)
        assertEquals("persona", prior["instructions"]?.jsonPrimitive?.content)
        assertEquals("state", prior.getValue("input").jsonArray.last().jsonObject["content"]?.jsonPrimitive?.content)
        val custom = request(relay, "gpt-6.3", "state", overrides = listOf(CustomBody("instructions", JsonPrimitive("custom"))))
        assertEquals("custom", custom["instructions"]?.jsonPrimitive?.content)
        assertEquals("state", custom.getValue("input").jsonArray.last().jsonObject["content"]?.jsonPrimitive?.content)
        assertTrue(usesGptChatPrefix("alias", overrides.reversed(), responses = false))
        for ((key, responses) in listOf("input" to true, "instructions" to true, "messages" to false)) {
            assertFalse(usesGptChatPrefix("gpt-6.3", listOf(CustomBody(key, JsonPrimitive("custom"))), responses))
        }
    }

    @Test fun chatCompletionsKeepsExplicitRolesAndToolPairsBeforeTheRuntimeTail() {
        val chat = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val tool = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Tool("call_1", "lookup", "{}", output = listOf(UIMessagePart.Text("result"))),
        ))
        fun turn(id: String, state: String, toolStep: Boolean) = chat.buildChatCompletionRequest(
            messages = listOf(
                UIMessage(role = MessageRole.SYSTEM, parts = listOf(
                    section("persona", SYSTEM_PROMPT_STABLE_SECTION),
                    section(state, SYSTEM_PROMPT_DYNAMIC_SECTION),
                )),
                UIMessage.system("custom"),
                UIMessage.user("question"),
            ) + if (toolStep) listOf(tool) else emptyList(),
            providerSetting = relay.copy(useResponseApi = false),
            params = TextGenerationParams(
                Model(modelId = id), moveMessagesAfterTools = toolStep,
                useGptChatPrefix = usesGptChatPrefix(id, emptyList(), responses = false),
            ),
        ).getValue("messages").jsonArray
        val id = "openai/gpt-6.3-astra"
        val first = turn(id, "state A", false)
        val second = turn(id, "state B", true)
        assertEquals(first.dropLast(1), second.take(3))
        assertEquals(listOf("system", "system", "user", "assistant", "tool", "system"),
            second.map { it.jsonObject["role"]?.jsonPrimitive?.content })
        assertEquals("state B", second.last().jsonObject["content"]?.jsonPrimitive?.content)
        for (legacy in listOf("gpt-6.1", "gemini-4", "deepseek-chat")) {
            assertEquals("user", turn(legacy, "state", false).last().jsonObject["role"]?.jsonPrimitive?.content)
        }
    }

    @Test fun triggeredSystemLoreKeepsItsDepthAndToolContinuationPrefixOnTheWire() {
        val prior = listOf(UIMessage.assistant("answer"), UIMessage.user("history"))
        val next = listOf(UIMessage.assistant("recent"), UIMessage.user("next"))
        val active = prior + UIMessage.system("triggered") + next
        val tool = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Tool("call_1", "lookup", "{}", listOf(UIMessagePart.Text("result"))),
        ))
        for (provider in listOf(relay, subscription)) {
            fun input(tail: List<UIMessage>, state: String) =
                request(provider, "gpt-6.3", state, tail).getValue("input").jsonArray
            val off = input(prior + next, "before")
            val on = input(active, "after")
            assertEquals(off.take(4), on.take(4))
            assertEquals("developer", on[4].jsonObject["role"]?.jsonPrimitive?.content)
            assertEquals("triggered", on[4].jsonObject["content"]?.jsonPrimitive?.content)
            assertEquals(off.drop(4), on.drop(5))
            assertEquals(on, input(active + tool, "continuation").take(on.size))
        }
    }
}
