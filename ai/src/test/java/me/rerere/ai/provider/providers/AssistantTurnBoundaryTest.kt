package me.rerere.ai.provider.providers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantTurnBoundaryTest {
    private val client = OkHttpClient()
    private val params = TextGenerationParams(Model(modelId = "test"), suppressContentLogs = true)
    private val openAI = ProviderSetting.OpenAI(baseUrl = "https://example.invalid/v1")
    private val claude = ClaudeProvider(client, null)
    private val google = GoogleProvider(client)
    private val oauth = GeminiOAuthProvider(
        client = client,
        tokenProvider = object : GeminiOAuthTokenProvider {
            override suspend fun getCredentials() = error("Serialization does not fetch credentials")
            override suspend fun markUnauthorized(accessToken: String) = Unit
        },
        googleWire = google,
    )
    private val chat = ChatCompletionsAPI(client, KeyRoulette.default())
    private val responses = ResponseAPI(client)

    private data class Wire(
        val name: String,
        val historyKey: String,
        val assistantRole: String,
        val callKey: String,
        val resultKey: String,
        val request: (List<UIMessage>) -> JsonObject,
    )

    private val wires = listOf(
        Wire("Google", "contents", "model", "functionCall", "functionResponse") { messages ->
            google.buildCompletionRequestBody(messages, params)
        },
        Wire("Gemini OAuth", "contents", "model", "functionCall", "functionResponse") { messages ->
            oauth.buildRequestContents(messages, params, "project")
        },
        Wire("Claude", "messages", "assistant", "tool_use", "tool_result") { messages ->
            claude.buildMessageRequest(ProviderSetting.Claude(promptCaching = true), messages, params)
        },
        Wire("Chat Completions", "messages", "assistant", "tool_calls", "tool_call_id") { messages ->
            chat.buildChatCompletionRequest(messages, params, openAI)
        },
        Wire("Responses", "input", "assistant", "function_call", "function_call_output") { messages ->
            responses.buildRequestBody(openAI, messages, params, stream = true)
        },
    )

    @Test
    fun assistantHistoryExtendsWithoutChangingTheSerializedPrefix() {
        val assistantTurns = (1..4).map { UIMessage.assistant("assistant turn $it") }
        val history = listOf(UIMessage.user("older user"), UIMessage.user("latest user")) + assistantTurns
        for (wire in wires) {
            val short = wire.request(history.take(4)).getValue(wire.historyKey).jsonArray
            val long = wire.request(history).getValue(wire.historyKey).jsonArray
            val merged = if (wire.historyKey == "contents") 1 else 0
            assertEquals(wire.name, expectedRoles(wire.assistantRole, 2).drop(merged), short.map(::role))
            assertEquals(wire.name, expectedRoles(wire.assistantRole, 4).drop(merged), long.map(::role))
            assertEquals(wire.name, listOf(3, 5, 7).map { it - merged }, long.indices.filter { text(long[it].jsonObject) == marker })
            assertEquals(wire.name, short.toString(), JsonArray(long.take(short.size)).toString())
        }
        assertEquals((1..4).map { "assistant turn $it" }, assistantTurns.map { it.toText() })
    }

    @Test
    fun existingToolCallAndResultPairsNeedNoBoundary() {
        val tool = UIMessagePart.Tool(
            toolCallId = "call_1",
            toolName = "get_time_info",
            input = "{}",
            output = listOf(UIMessagePart.Text("""{"time":"08:00"}""")),
        )
        val history = listOf(
            UIMessage.user("question"),
            UIMessage.assistant("prologue"),
            UIMessage.assistant("").copy(parts = listOf(tool)),
            UIMessage.assistant("final reply"),
        )
        for (wire in wires) {
            val entries = wire.request(history).getValue(wire.historyKey).jsonArray
            val callIndex = if (wire.historyKey == "contents") 1 else 2
            assertEquals(wire.name, callIndex + 3, entries.size)
            assertFalse(wire.name, entries.toString().contains(marker))
            assertTrue(wire.name, entries[callIndex].toString().contains(wire.callKey))
            assertTrue(wire.name, entries[callIndex + 1].toString().contains(wire.resultKey))
        }
    }

    @Test
    fun unsignedGeminiToolHistoryRemainsAnUnbrokenTextProjection() {
        val unsignedTool = UIMessagePart.Tool(
            toolCallId = "restore_1",
            toolName = "get_time_info",
            input = "{}",
            output = listOf(UIMessagePart.Text("08:00")),
        )
        val history = listOf(
            UIMessage.user("question"),
            UIMessage.assistant("prologue"),
            UIMessage.assistant("").copy(parts = listOf(unsignedTool)),
            UIMessage.assistant("final reply"),
        )
        val gemini = params.copy(model = Model(modelId = "gemini-3-flash-preview"))
        val googleContents = google.buildCompletionRequestBody(history, gemini).getValue("contents").jsonArray
        val oauthContents = oauth.buildRequestContents(history, gemini, "project").getValue("contents").jsonArray

        for (contents in listOf(googleContents, oauthContents)) {
            assertEquals(listOf("user", "model"), contents.map(::role))
            val parts = contents[1].jsonObject.getValue("parts").jsonArray
            assertEquals("prologue", parts.first().jsonObject.getValue("text").jsonPrimitive.content)
            assertTrue(parts[1].jsonObject.getValue("text").jsonPrimitive.content.startsWith("[Historical tool call: "))
            assertEquals("final reply", parts.last().jsonObject.getValue("text").jsonPrimitive.content)
            assertFalse(contents.toString().contains(marker))
        }
    }

    @Test
    fun geminiRelayToolTextIsNotAnAssistantTurnBoundary() {
        val history = listOf(
            UIMessage.assistant("prologue"),
            UIMessage.assistant("[Historical tool call: get_time_info; id=call]\nArguments: {}"),
            UIMessage.assistant("[Historical tool response]"),
            UIMessage.assistant("[Historical tool result: get_time_info; id=call]\nResult: 08:00"),
            UIMessage.assistant("final reply"),
        )
        val entries = chat.buildChatCompletionRequest(history, params, openAI).getValue("messages").jsonArray
        assertEquals(history.size, entries.size)
        assertFalse(entries.toString().contains(marker))
    }

    @Test
    fun claudeCacheControlStaysOnARealUserTurn() {
        val history = listOf(UIMessage.user("older user"), UIMessage.user("latest user")) +
            (1..4).map { UIMessage.assistant("assistant turn $it") }
        val entries = claude.buildMessageRequest(ProviderSetting.Claude(promptCaching = true), history, params)
            .getValue("messages").jsonArray.map { it.jsonObject }
        val cacheAnchors = entries.filter { it.toString().contains("cache_control") }
        assertEquals(listOf("older user"), cacheAnchors.map(::text))
    }

    @Test
    fun diagnosticsObserveBoundariesInCustomFinalMessages() {
        val override = Json.parseToJsonElement("""[
            {"role":"assistant","content":[{"type":"text","text":"one"}]},
            {"role":"assistant","content":"two"},
            {"role":"user","content":"real user"},
            {"role":"assistant","content":"three"}
        ]""").jsonArray
        var observed: JsonObject? = null
        val p = params.copy(
            customBody = listOf(CustomBody(key = "messages", value = override)),
            onRequestPrepared = { observed = it },
        )
        val request = chat.buildChatCompletionRequest(emptyList(), p, openAI)
        assertSame(request, observed)
        val entries = request.getValue("messages").jsonArray
        assertEquals(listOf("assistant", "user", "assistant", "user", "assistant"), entries.map(::role))
        assertEquals(marker, text(entries[1].jsonObject))
    }

    @Test
    fun mixedReasoningAndTextStayTogetherAcrossTheBoundary() {
        val examples = listOf(
            AssistantTurnProtocol.GOOGLE to """{"contents":[
                {"role":"model","parts":[{"text":"one"}]},
                {"role":"model","parts":[{"text":"thinking","thought":true},{"text":"two"}]}
            ]}""",
            AssistantTurnProtocol.CLAUDE to """{"messages":[
                {"role":"assistant","content":[{"type":"text","text":"one"}]},
                {"role":"assistant","content":[{"type":"thinking","thinking":"thinking"},{"type":"text","text":"two"}]}
            ]}""",
            AssistantTurnProtocol.CHAT_COMPLETIONS to """{"messages":[
                {"role":"assistant","content":"one"},
                {"role":"assistant","reasoning_content":"thinking","content":"two"}
            ]}""",
        )
        for ((protocol, example) in examples) {
            val request = Json.parseToJsonElement(example).jsonObject
            val key = request.keys.single()
            val original = request.getValue(key).jsonArray
            val separated = protocol.separate(request).getValue(key).jsonArray
            assertEquals(3, separated.size)
            assertEquals(original.first(), separated.first())
            assertEquals(marker, text(separated[1].jsonObject))
            assertEquals(original.last(), separated.last())
        }
    }

    @Test
    fun reasoningMediaAndInterveningEntriesDoNotQualify() {
        val examples = listOf(
            AssistantTurnProtocol.GOOGLE to """{"contents":[
                {"role":"model","parts":[{"text":"one"}]},
                {"role":"model","parts":[{"text":"thinking","thought":true}]},
                {"role":"model","parts":[{"text":"two"}]},
                {"role":"model","parts":[{"inlineData":{"data":"AA==","mimeType":"image/png"}}]}
            ]}""",
            AssistantTurnProtocol.CLAUDE to """{"messages":[
                {"role":"assistant","content":[{"type":"text","text":"one"}]},
                {"role":"assistant","content":[{"type":"thinking","thinking":"two"}]},
                {"role":"assistant","content":[{"type":"text","text":"three"}]}
            ]}""",
            AssistantTurnProtocol.CHAT_COMPLETIONS to """{"messages":[
                {"role":"assistant","content":"one"},
                {"role":"assistant","content":[{"type":"text","text":"two"},{"type":"image_url","image_url":{"url":"https://example.invalid/image"}}]},
                {"role":"assistant","reasoning_content":"thinking","content":""},
                {"role":"assistant","content":"four"}
            ]}""",
            AssistantTurnProtocol.RESPONSES to """{"input":[
                {"type":"message","role":"assistant","content":[{"type":"output_text","text":"one"}]},
                {"type":"reasoning","summary":[]},
                {"role":"assistant","content":"two"},
                {"role":"developer","content":"instruction"},
                {"role":"assistant","content":"three"}
            ]}""",
        )
        for ((protocol, example) in examples) {
            val request = Json.parseToJsonElement(example).jsonObject
            assertSame(protocol.name, request, protocol.separate(request))
        }
    }

    private fun role(entry: JsonElement) = entry.jsonObject.getValue("role").jsonPrimitive.content

    private fun expectedRoles(assistantRole: String, count: Int) = buildList {
        add("user")
        add("user")
        repeat(count) { index ->
            if (index > 0) add("user")
            add(assistantRole)
        }
    }

    private fun text(entry: JsonObject): String? =
        when (val content = entry["parts"] ?: entry["content"]) {
            is JsonPrimitive -> content.content
            is JsonArray -> content.singleOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
            else -> null
        }

    private companion object {
        const val marker = "[system_event: time_passed_no_user_reply]"
    }
}
