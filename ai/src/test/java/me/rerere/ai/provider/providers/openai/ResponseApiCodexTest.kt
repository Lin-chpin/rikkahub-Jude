package me.rerere.ai.provider.providers.openai

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.OpenAICodexCredentials
import me.rerere.ai.provider.OPENAI_CODEX_BASE_URL
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.SYSTEM_PROMPT_DYNAMIC_SECTION
import me.rerere.ai.ui.SYSTEM_PROMPT_SECTION_METADATA_KEY
import me.rerere.ai.ui.SYSTEM_PROMPT_STABLE_SECTION
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.AudioEncodingException
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.wrapPcmAsWav
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class ResponseApiCodexTest {
    @Test
    fun `Codex reuses the connection across shared pool eviction while API keys retain the shared pool`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url = "http://127.0.0.1:${server.address.port}"
        val peers = CopyOnWriteArrayList<InetSocketAddress>()
        val events = (
            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\n" +
                "data: {\"type\":\"response.completed\",\"response\":{}}\n\n"
        ).encodeToByteArray()
        server.createContext("/responses") { exchange ->
            peers.add(exchange.remoteAddress)
            exchange.requestBody.use { it.readBytes() }
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, events.size.toLong())
            exchange.responseBody.use { it.write(events) }
        }
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .callTimeout(5, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url("$url/responses").build())
            }
            .build()
        server.start()
        try {
            val api = ResponseAPI(client) { OpenAICodexCredentials("token", "refresh", "account") }
            val subscription = ProviderSetting.OpenAI(
                authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
                baseUrl = OPENAI_CODEX_BASE_URL,
                useResponseApi = true,
            )
            val messages = listOf(UIMessage.user("hello"))
            val params = TextGenerationParams(Model(modelId = "gpt-5.6-sol"), suppressContentLogs = true)
            api.streamText(subscription, messages, params).toList()
            client.connectionPool.evictAll()
            api.generateText(subscription, messages, params)
            assertEquals(2, peers.size)
            assertEquals(peers[0], peers[1])
            assertEquals(0, client.connectionPool.connectionCount())

            val relay = ProviderSetting.OpenAI(baseUrl = url, apiKey = "key", useResponseApi = true)
            api.streamText(relay, messages, params).toList()
            assertEquals(1, client.connectionPool.connectionCount())
        } finally {
            server.stop(0)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun explicitCatalogDenialOverridesReasoningFamilyInRequest() {
        val api = ResponseAPI(okhttp3.OkHttpClient())
        for (supported in listOf(false, true)) {
            val model = Model(modelId = "gpt-6.3-astra", reasoningFromApi = supported)
            val body = api.buildRequestBody(
                providerSetting = ProviderSetting.OpenAI(),
                messages = listOf(UIMessage.user("hello")),
                params = TextGenerationParams(model, reasoningLevel = ReasoningLevel.HIGH),
                stream = false,
            )
            assertEquals(supported, "reasoning" in body)
        }
    }

    @Test
    fun `Codex subscription always requests streaming`() {
        val body = ResponseAPI(okhttp3.OkHttpClient()).buildRequestBody(
            providerSetting = ProviderSetting.OpenAI(authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION),
            messages = listOf(UIMessage.user("hello")),
            params = TextGenerationParams(Model(modelId = "gpt-5.6-sol")),
            stream = false,
        )

        assertEquals("true", body["stream"]?.jsonPrimitive?.content)
    }

    @Test
    fun `Astra subscription preserves audio bytes and order in mixed and audio only turns`() {
        val file = Files.createTempFile("test voice ", ".m4a").toFile()
        try {
            val recording = byteArrayOf(0, 0, 0, 20) + "ftypM4A ".toByteArray() + ByteArray(128) { it.toByte() }
            file.writeBytes(recording)
            val wav = Base64.getEncoder().encodeToString(wrapPcmAsWav(byteArrayOf(0, 1, 2, 3)))
            for (usePrefix in listOf(true, false)) {
                val body = ResponseAPI(okhttp3.OkHttpClient()).buildRequestBody(
                    providerSetting = ProviderSetting.OpenAI(
                        baseUrl = OPENAI_CODEX_BASE_URL,
                        authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
                    ),
                    messages = listOf(
                        UIMessage.system("instructions"),
                        UIMessage(
                            role = MessageRole.USER,
                            parts = listOf(UIMessagePart.Audio("data:audio/x-wav;base64,$wav")),
                        ),
                        UIMessage.assistant("heard"),
                        UIMessage(
                            role = MessageRole.USER,
                            parts = listOf(
                                UIMessagePart.Text("listen"),
                                UIMessagePart.Audio(file.toURI().toASCIIString()),
                            ),
                        ),
                    ),
                    params = TextGenerationParams(
                        model = Model(modelId = "gpt-6.3-astra"),
                        useGptChatPrefix = usePrefix,
                        customHeaders = listOf(CustomHeader("session-id", "voice-session")),
                    ),
                    stream = false,
                )
                assertEquals(JsonPrimitive(true), body["stream"])
                assertEquals(JsonPrimitive(false), body["store"])
                assertEquals(JsonPrimitive("voice-session"), body["prompt_cache_key"])
                val input = body.getValue("input").jsonArray
                val history = input.takeLast(3).map { it.jsonObject }
                assertEquals(listOf("user", "assistant", "user"), history.map { it.getValue("role").jsonPrimitive.content })
                val previous = history.first().getValue("content").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive("data:audio/wav;base64,$wav"), previous["audio_url"])
                val current = history.last().getValue("content").jsonArray
                assertEquals(2, current.size)
                assertEquals(JsonPrimitive("listen"), current[0].jsonObject["text"])
                val audio = current[1].jsonObject
                assertEquals(setOf("type", "audio_url"), audio.keys)
                assertEquals(JsonPrimitive("input_audio"), audio["type"])
                assertEquals(
                    JsonPrimitive("data:audio/mp4;base64,${Base64.getEncoder().encodeToString(recording)}"),
                    audio["audio_url"],
                )
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `Responses keeps multiple audio parts and normalizes their MIME types`() {
        val formats = listOf("mp3" to "mpeg", "x-m4a" to "mp4", "ogg" to "ogg", "webm" to "webm")
        val message = UIMessage(
            role = MessageRole.USER,
            parts = formats.map { (source, _) -> UIMessagePart.Audio("data:audio/$source;base64,AQID") },
        )
        val input = ResponseAPI(okhttp3.OkHttpClient()).buildMessages(listOf(message))
        val content = input.single().jsonObject.getValue("content").jsonArray
        assertEquals(
            formats.map { (_, expected) -> "data:audio/$expected;base64,AQID" },
            content.map { it.jsonObject.getValue("audio_url").jsonPrimitive.content },
        )
    }

    @Test
    fun `Responses never sends audio from non user roles or tool output`() {
        val audio = UIMessagePart.Audio("data:audio/mp3;base64,AQID")
        val tool = UIMessagePart.Tool(
            toolCallId = "call_1",
            toolName = "lookup",
            input = "{}",
            output = listOf(audio, UIMessagePart.Text("result")),
        )
        val input = ResponseAPI(okhttp3.OkHttpClient()).buildMessages(
            messages = listOf(
                UIMessage(role = MessageRole.SYSTEM, parts = listOf(audio)),
                UIMessage(role = MessageRole.TOOL, parts = listOf(audio)),
                UIMessage(role = MessageRole.ASSISTANT, parts = listOf(audio, tool)),
            ),
            keepSystemPositions = true,
        )
        assertEquals(2, input.size)
        assertEquals(JsonPrimitive("result"), input.last().jsonObject["output"])
        assertFalse(input.toString().contains("AQID"))
    }

    @Test
    fun `Responses fails locally without exposing missing paths or invalid audio`() {
        val api = ResponseAPI(okhttp3.OkHttpClient())
        for (url in listOf(
            "file:///missing/private-recording.m4a",
            "data:audio/wav;base64,private-recording!",
            "data:audio/unknown;base64,AQID",
            "data:audio/mp4;base64,",
        )) {
            val failure = assertThrows(AudioEncodingException::class.java) {
                api.buildMessages(
                    listOf(
                        UIMessage(
                            role = MessageRole.USER,
                            parts = listOf(UIMessagePart.Audio(url), UIMessagePart.Text("listen")),
                        )
                    )
                )
            }
            assertFalse(failure.message.orEmpty().contains("private-recording"))
            assertNull(failure.cause)
        }
    }

    @Test
    fun `streaming chunks are aggregated for non streaming generation`() = runBlocking {
        val usage = TokenUsage(promptTokens = 3, completionTokens = 2, totalTokens = 5)
        val result = collectStreamingTextGeneration(
            model = Model(modelId = "gpt-5.6-sol"),
            stream = flowOf(
                textChunk("resp_1", "gpt-5.6-sol", "Hello"),
                textChunk("resp_1", "gpt-5.6-sol", " world", finishReason = "completed"),
                MessageChunk("resp_1", "gpt-5.6-sol", emptyList(), usage),
            ),
        )

        assertEquals("resp_1", result.id)
        assertEquals("completed", result.choices.single().finishReason)
        assertEquals(usage, result.usage)
        assertEquals(
            "Hello world",
            result.choices.single().message?.parts?.filterIsInstance<UIMessagePart.Text>()?.single()?.text,
        )
    }

    @Test
    fun `reasoning summary events produce one UI reasoning part`() = runBlocking {
        val result = collectStreamingTextGeneration(
            model = Model(modelId = "gpt-5.6-sol"),
            stream = flowOf(
                reasoningEvent("""
                    {"type":"response.reasoning_summary_part.added","item_id":"rs_1","part":{"type":"summary_text","text":""}}
                """),
                reasoningEvent("""
                    {"type":"response.reasoning_summary_text.delta","item_id":"rs_1","delta":"draft"}
                """),
                reasoningEvent("""
                    {"type":"response.reasoning_summary_part.done","item_id":"rs_1","part":{"type":"summary_text","text":"final"}}
                """),
                textChunk("resp_1", "gpt-5.6-sol", "answer", finishReason = "completed"),
            ),
        )

        assertEquals("final", result.choices.single().message?.parts
            ?.filterIsInstance<UIMessagePart.Reasoning>()?.single()?.reasoning)
    }

    @Test
    fun `reasoning history is not replayed as request input`() {
        val input = ResponseAPI(okhttp3.OkHttpClient()).buildMessages(
            listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Reasoning("old summary"),
                        UIMessagePart.Text("answer"),
                    ),
                )
            )
        )

        assertEquals(1, input.size)
        assertEquals("answer", input[0].jsonObject["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `DeepSeek Responses API replays reasoning_text history`() {
        val body = ResponseAPI(okhttp3.OkHttpClient()).buildRequestBody(
            providerSetting = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1"),
            messages = listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Reasoning("old reasoning"),
                        UIMessagePart.Text("answer"),
                    ),
                ),
            ),
            params = TextGenerationParams(
                model = Model(
                    modelId = "deepseek-flash",
                    abilities = listOf(ModelAbility.REASONING),
                    tools = setOf(BuiltInTools.Search),
                ),
                reasoningLevel = ReasoningLevel.HIGH,
            ),
            stream = true,
        )

        val reasoning = body["input"]!!.jsonArray.first {
            it.jsonObject["type"]?.jsonPrimitive?.content == "reasoning"
        }.jsonObject
        val content = reasoning["content"]!!.jsonArray.single().jsonObject
        assertEquals("reasoning_text", content["type"]?.jsonPrimitive?.content)
        assertEquals("old reasoning", content["text"]?.jsonPrimitive?.content)
        assertNull(reasoning["summary"])
    }

    @Test
    fun `DeepSeek repeats reasoning before each function call`() {
        val body = ResponseAPI(okhttp3.OkHttpClient()).buildRequestBody(
            providerSetting = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1"),
            messages = listOf(
                UIMessage.user("search"),
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Reasoning("thinking"),
                        UIMessagePart.Tool(
                            toolCallId = "call_1",
                            toolName = "search_web",
                            input = "{}",
                            output = listOf(UIMessagePart.Text("result 1")),
                        ),
                        UIMessagePart.Tool(
                            toolCallId = "call_2",
                            toolName = "get_time_info",
                            input = "{}",
                            output = listOf(UIMessagePart.Text("result 2")),
                        ),
                    ),
                ),
            ),
            params = TextGenerationParams(
                model = Model(
                    modelId = "deepseek-flash",
                    abilities = listOf(ModelAbility.REASONING),
                ),
            ),
            stream = true,
        )

        val input = body["input"]!!.jsonArray
        val functionCallIndexes = input.mapIndexedNotNull { index, item ->
            if (item.jsonObject["type"]?.jsonPrimitive?.content == "function_call") index else null
        }
        assertEquals(2, functionCallIndexes.size)
        functionCallIndexes.forEach { index ->
            assertEquals(
                "reasoning",
                input[index - 1].jsonObject["type"]?.jsonPrimitive?.content,
            )
        }
    }

    @Test
    fun missingAssistantImageNeverAddsUserInputOrAnEmptyItem() {
        val missing = UIMessagePart.Image("invalid:gone")
        val items = ResponseAPI(OkHttpClient()).buildMessages(listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(missing)),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(missing, UIMessagePart.Text("answer"))),
        ))
        val content = items.single().jsonObject.getValue("content").jsonArray
        assertEquals("output_text", content.single().jsonObject.getValue("type").jsonPrimitive.content)
    }

    @Test
    fun `Codex keeps encrypted reasoning history and requests encrypted content`() {
        val body = ResponseAPI(okhttp3.OkHttpClient()).buildRequestBody(
            providerSetting = ProviderSetting.OpenAI(authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION),
            messages = listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Reasoning("foreign"),
                        UIMessagePart.Reasoning("bad", metadata = buildJsonObject { put("encrypted_content", "null") }),
                        UIMessagePart.Reasoning(
                            reasoning = "summary",
                            metadata = buildJsonObject {
                                put("reasoning_id", "rs_1")
                                put("encrypted_content", "enc_1")
                            },
                        ),
                        UIMessagePart.Text("answer"),
                    ),
                ),
            ),
            params = TextGenerationParams(
                Model(
                    modelId = "gpt-5.6-sol",
                    abilities = listOf(ModelAbility.REASONING),
                )
            ),
            stream = true,
        )

        assertEquals("reasoning.encrypted_content", body["include"]?.jsonArray?.single()?.jsonPrimitive?.content)
        val reasoning = body["input"]!!.jsonArray.single {
            it.jsonObject["type"]?.jsonPrimitive?.content == "reasoning"
        }.jsonObject
        assertEquals("enc_1", reasoning["encrypted_content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `gpt 5 6 models are registered as reasoning models`() {
        listOf("gpt-5.6-Terra", "gpt-5.6-Luna", "gpt-5.6-Sol")
            .forEach { modelId ->
                assertEquals(
                    modelId,
                    listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                    ModelRegistry.MODEL_ABILITIES.getData(modelId),
                )
            }
        assertEquals(emptyList<ModelAbility>(), ModelRegistry.MODEL_ABILITIES.getData("gpt-5.6"))
        assertEquals(emptyList<ModelAbility>(), ModelRegistry.MODEL_ABILITIES.getData("gpt-5.6-mini"))
    }

    @Test
    fun `Codex Responses can request image generation for a supported model`() {
        val setting = ProviderSetting.OpenAI(
            baseUrl = OPENAI_CODEX_BASE_URL,
            authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
            useResponseApi = true,
        )
        val api = ResponseAPI(okhttp3.OkHttpClient())
        for (modelId in listOf("gpt-6.2-astra", "gpt-6.2-sol", "gpt-6-luna", "gpt-6.1-terra")) {
            val model = Model(modelId = modelId, tools = ModelRegistry.MODEL_BUILT_IN_TOOLS.getData(modelId))
            val body = api.buildRequestBody(
                providerSetting = setting,
                messages = listOf(UIMessage.user("draw a small red fox")),
                params = TextGenerationParams(
                    model,
                    customBody = listOf(CustomBody("store", JsonPrimitive(true)), CustomBody("instructions", JsonPrimitive(" "))),
                ),
                stream = true,
            )

            val imageTool = body["tools"]!!.jsonArray.single().jsonObject
            assertEquals("image_generation", imageTool["type"]?.jsonPrimitive?.content)
            assertEquals("gpt-image-2", imageTool["model"]?.jsonPrimitive?.content)
            assertEquals("image_generation", body["tool_choice"]!!.jsonObject["type"]?.jsonPrimitive?.content)
            assertEquals(JsonPrimitive(false), body["store"])
            assertEquals("You are a helpful assistant.", body["instructions"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `Codex request restores reasoning for a saved model without abilities`() {
        val body = ResponseAPI(okhttp3.OkHttpClient()).buildRequestBody(
            providerSetting = ProviderSetting.OpenAI(authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION),
            messages = listOf(UIMessage.user("hello")),
            params = TextGenerationParams(Model(modelId = "gpt-5.6-sol")),
            stream = true,
        )

        assertEquals("auto", body["reasoning"]?.jsonObject?.get("summary")?.jsonPrimitive?.content)
        assertEquals(
            "reasoning.encrypted_content",
            body["include"]?.jsonArray?.single()?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `chat completions omits reasoning unless assistant has a tool call`() {
        val api = ChatCompletionsAPI(okhttp3.OkHttpClient(), KeyRoulette.default())
        val assistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("private"),
                UIMessagePart.Text("answer"),
            ),
        )
        val request = api.buildChatCompletionRequest(
            messages = listOf(assistant),
            params = TextGenerationParams(Model(modelId = "deepseek-chat")),
            providerSetting = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com"),
        )
        assertNull(request["messages"]!!.jsonArray.single().jsonObject["reasoning_content"])

        val withTool = assistant.copy(
            parts = assistant.parts + UIMessagePart.Tool(
                toolCallId = "call_1",
                toolName = "lookup",
                input = "{}",
            )
        )
        val toolRequest = api.buildChatCompletionRequest(
            messages = listOf(withTool),
            params = TextGenerationParams(Model(modelId = "deepseek-chat")),
            providerSetting = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com"),
        )
        assertEquals(
            "private",
            toolRequest["messages"]!!.jsonArray.first {
                it.jsonObject["role"]?.jsonPrimitive?.content == "assistant"
            }.jsonObject["reasoning_content"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `dynamic system context is placed after the stable prefix`() {
        val body = ResponseAPI(okhttp3.OkHttpClient()).buildRequestBody(
            providerSetting = ProviderSetting.OpenAI(authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION),
            messages = listOf(
                UIMessage.system(
                    "stable instructions\n\n" +
                        "The following is a compressed summary of earlier messages in this conversation.\n" +
                        "dynamic context"
                ),
                UIMessage.user("current question"),
            ),
            params = TextGenerationParams(Model(modelId = "gpt-5.5")),
            stream = true,
        )

        assertEquals("stable instructions", body["instructions"]?.jsonPrimitive?.content)
        val input = body["input"]!!.jsonArray
        assertEquals("user", input[0].jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals(
            "The following is a compressed summary of earlier messages in this conversation.\n" +
                "dynamic context",
            input[1].jsonObject["content"]?.jsonPrimitive?.content,
        )
        assertEquals("current question", input[0].jsonObject["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `Codex gpt 5 6 uses implicit caching without explicit breakpoints`() {
        val body = ResponseAPI(okhttp3.OkHttpClient()).buildRequestBody(
            providerSetting = ProviderSetting.OpenAI(
                baseUrl = "https://chatgpt.com/backend-api/codex",
                authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
            ),
            messages = listOf(
                UIMessage(
                    role = MessageRole.SYSTEM,
                    parts = listOf(
                        UIMessagePart.Text(
                            "stable instructions",
                            metadata = buildJsonObject {
                                put(SYSTEM_PROMPT_SECTION_METADATA_KEY, SYSTEM_PROMPT_STABLE_SECTION)
                            },
                        ),
                        UIMessagePart.Text(
                            "dynamic context",
                            metadata = buildJsonObject {
                                put(SYSTEM_PROMPT_SECTION_METADATA_KEY, SYSTEM_PROMPT_DYNAMIC_SECTION)
                            },
                        ),
                    ),
                ),
                UIMessage.user("current question"),
            ),
            params = TextGenerationParams(
                model = Model(modelId = "gpt-5.6-luna"),
                customHeaders = listOf(CustomHeader("session-id", "conversation-1")),
            ),
            stream = true,
        )

        assertEquals("stable instructions", body["instructions"]?.jsonPrimitive?.content)
        assertNull(body["prompt_cache_options"])
        assertEquals("conversation-1", body["prompt_cache_key"]?.jsonPrimitive?.content)
        assertEquals("user", body["input"]!!.jsonArray.first().jsonObject["role"]?.jsonPrimitive?.content)
        assertFalse(body.toString().contains("prompt_cache_breakpoint"))
    }

    @Test
    fun `Codex keeps tool results compatible with implicit caching`() {
        val body = ResponseAPI(okhttp3.OkHttpClient()).buildRequestBody(
            providerSetting = ProviderSetting.OpenAI(
                baseUrl = "https://chatgpt.com/backend-api/codex",
                authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
            ),
            messages = listOf(
                UIMessage.user("look this up"),
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "call_1",
                            toolName = "lookup",
                            input = "{}",
                            output = listOf(UIMessagePart.Text("result")),
                        )
                    ),
                ),
                UIMessage.user("continue"),
            ),
            params = TextGenerationParams(Model(modelId = "gpt-5.6-luna")),
            stream = true,
        )

        val toolOutput = body["input"]!!.jsonArray.first {
            it.jsonObject["type"]?.jsonPrimitive?.content == "function_call_output"
        }.jsonObject["output"]
        assertEquals("result", toolOutput?.jsonPrimitive?.content)
        assertFalse(body.toString().contains("prompt_cache_breakpoint"))
    }

    private fun textChunk(
        id: String,
        model: String,
        text: String,
        finishReason: String? = null,
    ) = MessageChunk(
        id = id,
        model = model,
        choices = listOf(
            UIMessageChoice(
                index = 0,
                delta = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text(text)),
                ),
                message = null,
                finishReason = finishReason,
            )
        ),
    )

    private fun reasoningEvent(json: String): MessageChunk =
        parseResponseReasoningEvent(Json.parseToJsonElement(json).jsonObject)!!
}
