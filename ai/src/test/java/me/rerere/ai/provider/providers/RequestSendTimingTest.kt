package me.rerere.ai.provider.providers

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OPENAI_CODEX_BASE_URL
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.OpenAICodexCredentials
import me.rerere.ai.provider.ProviderRequestDiagnosticContext
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.Logging
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class RequestSendTimingTest {
    @get:Rule val folder = TemporaryFolder()

    private val messages = listOf(UIMessage.user("private-prompt-你好"))
    private val params = TextGenerationParams(
        model = Model(modelId = "gpt-6.3-astra"),
        suppressContentLogs = true,
        diagnosticContext = ProviderRequestDiagnosticContext(
            "Normal", 0, 0, stepId = 963L, startedAtNanos = System.nanoTime() - TimeUnit.SECONDS.toNanos(1),
        ),
    )
    private val subscription = ProviderSetting.OpenAI(
        authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
        baseUrl = OPENAI_CODEX_BASE_URL,
        useResponseApi = true,
    )
    private val received = CopyOnWriteArrayList<ByteArray>()
    private val listenerBytes = CopyOnWriteArrayList<Long>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val baseUrl = "http://127.0.0.1:${server.address.port}"
    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .callTimeout(5, TimeUnit.SECONDS)
        .eventListener(object : EventListener() {
            override fun requestBodyEnd(call: Call, byteCount: Long) {
                listenerBytes.add(byteCount)
            }
        })
        .build()

    @Before
    fun setup() {
        DiagnosticLogStore.initialize(folder.root)
        Logging.clear()
        server.start()
    }

    @After
    fun cleanup() {
        server.stop(0)
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        Logging.clear()
    }

    @Test
    fun `Codex SSE and collected subscription use the same clock and preserve the listener`() = runBlocking {
        val headers = CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            headers.add(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            headers.add(exchange.requestHeaders.getFirst("ChatGPT-Account-Id").orEmpty())
            headers.add(exchange.requestHeaders.getFirst("Accept").orEmpty())
            exchange.respond(
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"private-reply\"}\n\n" +
                    "data: {\"type\":\"response.completed\",\"response\":{}}\n\n",
                "text/event-stream",
            )
        }
        val localClient = client.newBuilder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url("$baseUrl/responses").build())
        }.build()
        val api = ResponseAPI(localClient) { OpenAICodexCredentials("private-token", "private-refresh", "private-account") }
        assertTrue(api.streamText(subscription, messages, params).toList().isNotEmpty())
        assertTrue(api.generateText(subscription, messages, params).choices.isNotEmpty())

        assertEquals(List(2) { listOf("Bearer private-token", "private-account", "text/event-stream") }.flatten(), headers)
        val events = timings()
        assertEquals(2, events.size)
        assertEquals(listenerBytes, received.map { it.size.toLong() })
        events.forEachIndexed { index, fields ->
            val content = received[index].decodeToString()
            assertTrue(content.contains("private-prompt"))
            val request = Json.parseToJsonElement(content).jsonObject
            assertEquals("true", request.getValue("stream").jsonPrimitive.content)
            assertEquals("gpt-6.3-astra", request.getValue("model").jsonPrimitive.content)
            assertEquals("openai_responses", fields.getValue("provider").jsonPrimitive.content)
            assertEquals(963L, fields.number("step_id"))
            assertEquals(200L, fields.number("status_code"))
            assertEquals(listenerBytes[index], fields.number("size_bytes"))
            listOf("auth_ms", "serialize_ms", "payload_build_ms", "before_request_headers_ms", "request_body_write_ms")
                .forEach { assertTrue(fields.number(it) >= 0) }
            val start = fields.number("request_start_ms")
            assertTrue(start >= 1000)
            val end = start + fields.number("client_request_body_end_ms") + fields.number("response_headers_wait_ms")
            assertTrue(fields.number("response_headers_ms") in end..(end + 2))
        }
        val summaries = Logging.getTextLogs().filter { it.tag == "RequestSendTiming" }
        assertEquals(2, summaries.size)
        summaries.forEach {
            assertTrue(it.message.contains("step_id=963"))
            assertTrue(it.message.contains("request_body_write_ms="))
            assertFalse(it.message.contains("private-"))
            assertFalse(it.message.contains("gpt-6.3-astra"))
        }
        assertFalse(DiagnosticLogStore.readEventsJsonl().contains("private-"))
    }

    @Test
    fun `non streaming relay requests without a diagnostic context still record wire bytes`() = runBlocking {
        server.createContext("/responses") { it.respond("""{"output":[]}""") }
        server.createContext("/chat/completions") { it.respond("""{"choices":[{"message":{"content":"ok"}}]}""") }
        server.createContext("/models/") { it.respond("""{"candidates":[{"content":{"parts":[{"text":"ok"}]}}]}""") }
        server.createContext("/messages") { it.respond("""{"content":[{"type":"text","text":"ok"}]}""") }
        val bare = params.copy(diagnosticContext = null)
        val openAI = ProviderSetting.OpenAI(baseUrl = baseUrl, apiKey = "private-key")
        ResponseAPI(client).generateText(openAI, messages, bare)
        ChatCompletionsAPI(client, KeyRoulette.default()).generateText(openAI, messages, bare)
        GoogleProvider(client).generateText(ProviderSetting.Google(baseUrl = baseUrl, apiKey = "private-key"), messages, bare)
        ClaudeProvider(client).generateText(ProviderSetting.Claude(baseUrl = baseUrl, apiKey = "private-key"), messages, bare)

        val events = timings()
        assertEquals(
            listOf("openai_responses", "openai_chat_completions", "google", "claude"),
            events.map { it.getValue("provider").jsonPrimitive.content },
        )
        events.forEachIndexed { index, fields ->
            assertEquals(received[index].size.toLong(), fields.number("size_bytes"))
            assertTrue(fields.number("request_body_write_ms") >= 0)
            assertFalse("step_id" in fields)
            assertFalse("response_headers_ms" in fields)
        }
        assertTrue("connect_ms" in events.first())
        assertTrue(events.drop(1).any { "connect_ms" !in it })
    }

    @Test
    fun `intermediate response does not hide the final request body or headers`() = runBlocking {
        server.createContext("/probe") {
            it.sendResponseHeaders(503, -1)
            it.close()
        }
        server.createContext("/responses") { it.respond("""{"output":[]}""") }
        val retrying = client.newBuilder().addInterceptor { chain ->
            val probe = chain.request().newBuilder().url("$baseUrl/probe").get().build()
            chain.proceed(probe).close()
            chain.proceed(chain.request())
        }.build()
        val setting = ProviderSetting.OpenAI(baseUrl = baseUrl, apiKey = "private-key")
        ResponseAPI(retrying).generateText(setting, messages, params)
        val fields = timings().single()
        assertEquals(200L, fields.number("status_code"))
        assertEquals(received.single().size.toLong(), fields.number("size_bytes"))
        assertTrue(fields.number("response_headers_ms") >= fields.number("request_start_ms"))
    }

    @Test
    fun `subscription credential cancellation stops before sending and does not expose details`() = runBlocking {
        val api = ResponseAPI(client) { throw CancellationException("private-cancel") }
        val failure = runCatching { api.streamText(subscription, messages, params).toList() }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        val fields = timings().single()
        assertEquals("cancelled", fields.getValue("result").jsonPrimitive.content)
        assertTrue(fields.number("auth_ms") >= 0)
        assertFalse("request_body_write_ms" in fields)
        assertFalse("response_headers_ms" in fields)
        assertFalse(DiagnosticLogStore.readEventsJsonl().contains("private-cancel"))
    }

    @Test
    fun `transport failure records a single failed send without a fabricated response`() = runBlocking {
        val broken = client.newBuilder().addInterceptor { throw IOException("private-error") }.build()
        val api = ResponseAPI(broken)
        val setting = ProviderSetting.OpenAI(baseUrl = baseUrl, apiKey = "private-key")
        assertTrue(runCatching { api.generateText(setting, messages, params) }.isFailure)
        val fields = timings().single()
        assertEquals("failed", fields.getValue("result").jsonPrimitive.content)
        assertEquals(963L, fields.number("step_id"))
        assertFalse("client_request_body_end_ms" in fields)
        assertFalse("response_headers_ms" in fields)
        assertFalse(DiagnosticLogStore.readEventsJsonl().contains("private-error"))
    }

    private fun HttpExchange.respond(text: String, contentType: String = "application/json") {
        received.add(requestBody.use { it.readBytes() })
        val bytes = text.encodeToByteArray()
        responseHeaders.set("Content-Type", contentType)
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun timings() = DiagnosticLogStore.readEventsJsonl().lineSequence()
        .filter(String::isNotBlank)
        .map { Json.parseToJsonElement(it).jsonObject }
        .filter { it.getValue("event").jsonPrimitive.content == "request_send_timing" }
        .map { it.getValue("fields").jsonObject }
        .toList()

    private fun JsonObject.number(name: String) = getValue(name).jsonPrimitive.long
}
