package me.rerere.ai.provider.providers

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderRequestDiagnosticContext
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.common.android.DiagnosticLogStore
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GeminiRequestSendTimingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val params = TextGenerationParams(
        model = Model(modelId = "gemini-test"),
        diagnosticContext = ProviderRequestDiagnosticContext("Normal", 0, 0, stepId = 71L, startedAtNanos = System.nanoTime()),
    )

    @Test
    fun `stream request exports client timings without credentials or payload`() = runBlocking {
        DiagnosticLogStore.initialize(folder.root)
        val receivedBytes = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            receivedBytes.set(exchange.requestBody.use { it.readBytes().size })
            val stream = ("data: {\"response\":{\"candidates\":[{\"content\":" +
                "{\"role\":\"model\",\"parts\":[{\"text\":\"hello\"}]}}]}}\n\n").encodeToByteArray()
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, stream.size.toLong())
            exchange.responseBody.use { it.write(stream) }
        }
        server.start()
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .callTimeout(5, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url("http://127.0.0.1:${server.address.port}/").build())
            }
            .build()
        try {
            val provider = GeminiOAuthProvider(client, tokenProvider(), GoogleProvider(client))
            assertTrue(provider.streamText(listOf(UIMessage.user("private-prompt")), params).toList().isNotEmpty())

            val logs = DiagnosticLogStore.readEventsJsonl()
            val fields = timingFields(logs)
            assertEquals("gemini_oauth", fields.getValue("provider").jsonPrimitive.content)
            assertEquals("Normal", fields.getValue("source").jsonPrimitive.content)
            assertEquals(71L, fields.getValue("step_id").jsonPrimitive.long)
            assertEquals(200L, fields.getValue("status_code").jsonPrimitive.long)
            assertTrue(receivedBytes.get() > 0)
            assertEquals(receivedBytes.get().toLong(), fields.getValue("size_bytes").jsonPrimitive.long)
            val requiredTimings = listOf(
                "auth_ms", "payload_build_ms", "serialize_ms", "connect_ms", "before_request_headers_ms",
                "request_body_write_ms", "client_request_body_end_ms", "response_headers_wait_ms",
                "request_start_ms", "response_headers_ms",
            )
            requiredTimings.forEach { assertTrue(fields.getValue(it).jsonPrimitive.long >= 0) }
            assertTrue(fields.getValue("client_request_body_end_ms").jsonPrimitive.long >=
                fields.getValue("before_request_headers_ms").jsonPrimitive.long)
            assertFalse("tls_ms" in fields)
            assertFalse(logs.contains("private-prompt"))
            assertFalse(logs.contains("private-token"))
            assertFalse(logs.contains("private-project"))
        } finally {
            server.stop(0)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `credential failure records auth without claiming the request was sent`() = runBlocking {
        DiagnosticLogStore.initialize(folder.root)
        val failure = IOException("private-credential-error")
        val client = OkHttpClient.Builder().addInterceptor { error("No HTTP request expected") }.build()
        val provider = GeminiOAuthProvider(client, tokenProvider(failure), GoogleProvider(client))

        val result = runCatching { provider.streamText(listOf(UIMessage.user("hello")), params).toList() }

        assertEquals(IOException::class.java, result.exceptionOrNull()?.javaClass)
        assertEquals(failure.message, result.exceptionOrNull()?.message)
        val logs = DiagnosticLogStore.readEventsJsonl()
        val fields = timingFields(logs)
        assertEquals("failed", fields.getValue("result").jsonPrimitive.content)
        assertTrue(fields.getValue("auth_ms").jsonPrimitive.long >= 0)
        assertFalse("serialize_ms" in fields)
        assertFalse("client_request_body_end_ms" in fields)
        assertFalse("response_headers_ms" in fields)
        assertFalse(logs.contains("private-credential-error"))
    }

    private fun timingFields(logs: String) = logs.lineSequence()
        .filter(String::isNotBlank)
        .map { Json.parseToJsonElement(it).jsonObject }
        .single { it.getValue("event").jsonPrimitive.content == "request_send_timing" }
        .getValue("fields").jsonObject

    private fun tokenProvider(failure: IOException? = null) = object : GeminiOAuthTokenProvider {
        override suspend fun getCredentials(): GeminiOAuthCredentials {
            failure?.let { throw it }
            return GeminiOAuthCredentials("private-token", "private-project")
        }

        override suspend fun markUnauthorized(accessToken: String) = Unit
    }
}
