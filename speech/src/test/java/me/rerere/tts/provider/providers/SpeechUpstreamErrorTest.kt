package me.rerere.tts.provider.providers

import me.rerere.asr.asrHandshakeErrorCode
import me.rerere.asr.realtimeAsrErrorMessage
import me.rerere.common.http.SseEvent
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSProviderKind
import me.rerere.tts.provider.createTTSProviderHttpException
import me.rerere.tts.provider.createTTSProviderSseFailure
import me.rerere.tts.controller.safeTtsErrorMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechUpstreamErrorTest {
    private val rejection = """{"error":{"code":"quota_exceeded","message":"sensitive"}}"""

    private fun response(body: String, type: String, status: Int) = Response.Builder()
        .request(Request.Builder().url("https://example.invalid").build())
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("")
        .body(body.toResponseBody(type.toMediaType()))
        .build()

    @Test
    fun numericProviderCodesNeverHideStructuredReasonsOrKnownHttpFailures() {
        val body = """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED"}}"""
        val gemini = TTSProviderKind.GEMINI
        val json = assertThrows(TTSProviderException::class.java) { decodeGeminiTtsAudio(body) }
        assertTrue("额度" in safeTtsErrorMessage(json))
        assertTrue("额度" in safeTtsErrorMessage(createTTSProviderHttpException(gemini, 429, body)))
        val sse = createTTSProviderSseFailure(gemini, null, null, "400", "INVALID_ARGUMENT")
        assertTrue("参数" in safeTtsErrorMessage(sse))
        val fallback = createTTSProviderHttpException(gemini, 429, """{"error":{"code":123456}}""")
        val message = safeTtsErrorMessage(fallback)
        assertTrue("123456" in message && "HTTP 429" in message && "频率" in message)
        response(body, "application/json", 429).use {
            assertTrue("额度" in realtimeAsrErrorMessage("ASR", providerCode = it.asrHandshakeErrorCode()))
        }
        assertTrue("身份验证失败" in realtimeAsrErrorMessage("ASR", httpStatus = 401, providerCode = "9999"))
    }

    @Test
    fun audioEndpointsDetectJsonRejectionsWithoutConsumingTheAudioStream() {
        response(rejection, "application/json; charset=utf-8", 200).use {
            val error = assertThrows(TTSProviderException::class.java) {
                it.checkSpeechResponse(TTSProviderKind.OPENAI_COMPATIBLE)
            }
            assertFalse(error.message.orEmpty().contains("sensitive"))
        }
        response("audio", "audio/mpeg", 200).use {
            it.checkSpeechResponse(TTSProviderKind.ELEVENLABS)
            assertEquals("audio", it.body.string())
        }
    }

    @Test
    fun structuredSpeechRejectionsAreNotReportedAsDecodingFailures() {
        assertThrows(TTSProviderException::class.java) { parseQwenSseAudioData(rejection) }
        assertThrows(TTSProviderException::class.java) { decodeGeminiTtsAudio(rejection) }
        val processor = MiMoSseProcessor("model", "voice")
        assertThrows(TTSProviderException::class.java) {
            processor.process(SseEvent.Event(null, "error", rejection))
        }
        assertThrows(TTSProviderException::class.java) {
            processor.process(SseEvent.Failure(null, null, safeErrorCode = "quota_exceeded", responseFormatInvalid = true))
        }
        assertEquals(null, decodeMiMoAudioData("""{"choices":[],"status":1}"""))
        assertEquals(1, parseQwenSseAudioData("""{"output":{"audio":{"data":"YQ=="}}}""")?.first?.size)
    }

    @Test
    fun fishAudioNumericCodesSurviveMessagePackAndUnknownTextIsDiscarded() {
        val frame = byteArrayOf(0x81.toByte(), 0xa4.toByte()) + "code".toByteArray() +
            byteArrayOf(0xcd.toByte(), 0x03, 0xf0.toByte())
        val event = decodeFishAudioEvent(frame)
        assertEquals(1008L, event["code"])
        assertTrue(fishAudioFailure(event) is TTSProviderException)
        assertFalse(fishAudioFailure(mapOf("error" to "sensitive")).message.orEmpty().contains("sensitive"))
    }

    @Test
    fun failedAsrHandshakeShowsOnlyTheStructuredReason() {
        response(rejection, "application/json", 403).use {
            val code = it.asrHandshakeErrorCode()
            assertEquals("quota_exceeded", code)
            val message = realtimeAsrErrorMessage("ASR", httpStatus = 403, providerCode = code)
            assertTrue(message.contains("额度"))
            assertFalse(message.contains("sensitive"))
        }
    }
}
