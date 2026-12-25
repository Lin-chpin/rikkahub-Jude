package me.rerere.tts.provider.providers

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.tts.provider.TTSProviderErrorCode
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSResponseParsingException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class MiniMaxSpeechStreamTest {
    private val first = """{"data":{"status":1,"audio":"0102","ced":"a"},"base_resp":{"status_code":0}}"""
    private fun end(audio: String) = """{"data":{"status":2,"audio":"$audio"}}"""
    private fun events(vararg packets: String) = packets.joinToString("") { "data: $it\n\n" }

    private fun MiniMaxSpeechStream.receive(
        body: String,
        type: String = "text/event-stream",
        status: Int = 200,
    ): ByteArray {
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(status).message("test").body(body.toResponseBody(type.toMediaType())).build()
        }.build()
        val request = Request.Builder().url("https://example.invalid/t2a_v2").build()
        try {
            return runBlocking {
                withTimeout(5000) {
                    audio(client, request).toList().flatMap { it.audioBytes.toList() }.toByteArray()
                }
            }
        } finally {
            client.dispatcher.executorService.shutdown()
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun emptyTerminalAfterAudioCompletesWithoutReplayingOrDroppingData() {
        for (last in listOf(end(""), """{"data":{"status":2}}""", """{"data":{"status":2,"audio":null}}""")) {
            val stream = MiniMaxSpeechStream()
            assertArrayEquals(byteArrayOf(1, 2), stream.receive(events(first, last, first)))
            assertEquals("empty_terminal", stream.outcome)
            assertEquals(2, stream.packetStatus)
            assertEquals(1, stream.chunks)
            assertEquals(2L, stream.bytes)
        }
    }

    @Test
    fun intermediatePacketCannotCompleteARecordingWithoutAnEndMarker() {
        val json = MiniMaxSpeechStream()
        assertThrows(TTSResponseParsingException::class.java) { json.receive(first, "application/json") }
        assertEquals("invalid_status", json.outcome)
        assertEquals(0, json.chunks)
        val truncated = MiniMaxSpeechStream()
        assertThrows(TTSResponseParsingException::class.java) { truncated.receive(events(first)) }
        assertEquals("invalid_status", truncated.outcome)
        assertEquals(1, truncated.chunks)
        assertArrayEquals(byteArrayOf(1, 2), MiniMaxSpeechStream().receive(events(first, "[DONE]")))
    }

    @Test
    fun stripsOnlyVerifiedTerminalPrefixAndPreservesIncrementalTail() {
        for ((last, expected) in listOf(
            "0102" to byteArrayOf(1, 2),
            "010203" to byteArrayOf(1, 2, 3),
            "030405" to byteArrayOf(1, 2, 3, 4, 5),
            "03" to byteArrayOf(1, 2, 3),
        )) {
            val stream = MiniMaxSpeechStream()
            assertArrayEquals(expected, stream.receive(events(first, end(last))))
            assertEquals(if (last.startsWith("0102")) "aggregate_skipped" else "success", stream.outcome)
        }
    }

    @Test
    fun emptyProgressDoesNotInterruptAudioOrHideFailure() {
        val progress = """{"base_resp":{"status_code":0},"data":{"status":1,"audio":""}}"""
        val stream = MiniMaxSpeechStream()
        val result = stream.receive(events(progress, first, first, first, first, first, progress,
            """{"data":{"status":1,"audio":null}}""", """{"data":{"status":1}}""", end("03")))
        assertArrayEquals(byteArrayOf(1,2,1,2,1,2,1,2,1,2,3), result)
        assertEquals(6, stream.chunks)
        assertEquals(11L, stream.bytes)
        assertArrayEquals(byteArrayOf(1, 2), MiniMaxSpeechStream().receive(events(first, progress, end(""))))
        assertThrows(TTSResponseParsingException::class.java) { MiniMaxSpeechStream().receive(events(progress, end(""))) }
        val failure = assertThrows(TTSProviderException::class.java) {
            MiniMaxSpeechStream().receive(events(first, progress, """{"base_resp":{"status_code":2054}}"""))
        }
        assertEquals(TTSProviderErrorCode.VOICE_NOT_FOUND, failure.providerCode)
        val message = me.rerere.tts.controller.safeTtsErrorMessage(IOException("wrapped", failure))
        assertTrue("2054" in message && "音色不存在" in message)
    }

    @Test
    fun rejectsEmptyStreamInvalidStatusAndCorruptionEvenAfterAudio() {
        for (body in listOf("", events(end("")), events(first, """{"data":{"status":1,"audio":""}}"""),
            events(first, end("0z")), events(first, end("a")), events("""{"data":{"status":9,"audio":"01"}}"""))) {
            assertThrows(TTSResponseParsingException::class.java) { MiniMaxSpeechStream().receive(body) }
        }
    }

    @Test
    fun jsonAndSseErrorsRetainBusinessCodeWithoutResponseText() {
        for ((code, reason) in mapOf(1002 to TTSProviderErrorCode.RATE_LIMITED,
            1004 to TTSProviderErrorCode.AUTHENTICATION_ERROR, 1008 to TTSProviderErrorCode.INSUFFICIENT_QUOTA,
            2013 to TTSProviderErrorCode.INVALID_PARAMETER, 2054 to TTSProviderErrorCode.VOICE_NOT_FOUND)) {
            val body = """{"base_resp":{"status_code":$code,"status_msg":"private input"}}"""
            for (sse in listOf(false, true)) {
                val stream = MiniMaxSpeechStream()
                val failure = assertThrows(TTSProviderException::class.java) {
                    if (sse) stream.receive(events(first, body))
                    else stream.receive(body, "application/json; charset=utf-8")
                }
                assertEquals(reason, failure.providerCode)
                assertFalse(failure.stackTraceToString().contains("private input"))
                assertEquals(code, stream.providerCode)
                assertEquals(200, stream.httpStatus)
                assertEquals(if (sse) "sse" else "json", stream.format)
                assertEquals("provider_error", stream.outcome)
            }
        }
    }

    @Test
    fun acceptsCompleteJsonAndPreservesHttpAndNetworkFailures() {
        assertArrayEquals(byteArrayOf(10), MiniMaxSpeechStream().receive(end("0a"), "application/json"))
        val http = assertThrows(TTSProviderException::class.java) {
            MiniMaxSpeechStream().receive("busy", "text/plain", 429)
        }
        assertEquals(429, http.statusCode)
        val stream = MiniMaxSpeechStream()
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()
        try {
            assertThrows(IOException::class.java) {
                runBlocking { withTimeout(5000) { stream.audio(client, Request.Builder().url("https://example.invalid").build()).toList() } }
            }
            assertEquals("transport_error", stream.outcome)
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun singleResponseDecodesCompleteJsonAndRejectsIncompleteOrEmptyAudio() {
        val stream = MiniMaxSpeechStream()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("ok").body(end("0a0b").toResponseBody("application/json".toMediaType())).build()
        }.build()
        try {
            val chunk = stream.decodeSingleResponse(client, Request.Builder().url("https://example.invalid/t2a_v2").build())
            assertArrayEquals(byteArrayOf(10, 11), chunk.audioBytes)
            assertEquals(2, chunk.status)
            assertEquals("json", stream.format)
            assertEquals(200, stream.httpStatus)
            assertEquals(1, stream.chunks)
            assertEquals(2L, stream.bytes)
        } finally {
            client.dispatcher.executorService.shutdown()
        }

        val badClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("ok").body(first.toResponseBody("application/json".toMediaType())).build()
        }.build()
        try {
            val badStream = MiniMaxSpeechStream()
            assertThrows(TTSResponseParsingException::class.java) {
                badStream.decodeSingleResponse(badClient, Request.Builder().url("https://example.invalid/t2a_v2").build())
            }
            assertEquals("invalid_status", badStream.outcome)
        } finally {
            badClient.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun requestBodyUsesStreamFalseForNonRealtimeAndOmitsStreamOptions() {
        val provider = MiniMaxTTSProvider()
        val setting = me.rerere.tts.provider.TTSProviderSetting.MiniMax(
            id = kotlin.uuid.Uuid.random(),
            name = "MiniMax",
            apiKey = "test-key",
            model = "speech-2.6-hd",
            voiceId = "voice-1",
        )
        val req = me.rerere.tts.model.TTSRequest(text = "你好，这是文字转语音测试。")
        val nonStream = provider.buildRequestBody(setting, req, stream = false)
        assertEquals("false", nonStream["stream"].toString())
        assertFalse(nonStream.containsKey("stream_options"))
        val streaming = provider.buildRequestBody(setting, req, stream = true)
        assertEquals("true", streaming["stream"].toString())
        assertTrue(streaming.containsKey("stream_options"))
    }
}
