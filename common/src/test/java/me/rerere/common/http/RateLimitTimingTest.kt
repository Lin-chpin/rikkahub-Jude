package me.rerere.common.http

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class RateLimitTimingTest {
    private val fixedNow = Instant.parse("2026-12-11T10:00:00Z").toEpochMilli()

    private fun buildResponse(
        code: Int = 429,
        body: String = "{}",
        headers: Map<String, String> = emptyMap(),
    ): Response = Response.Builder()
        .request(Request.Builder().url("https://example.invalid/v1/images/generations").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("Too Many Requests")
        .apply { headers.forEach { (k, v) -> header(k, v) } }
        .body(body.toResponseBody())
        .build()

    @Test
    fun parsesRetryAfterSecondsAndHttpDate() {
        val numeric = buildResponse(headers = mapOf("Retry-After" to "12.2"))
        val numericTiming = parseRateLimitTiming(numeric, null, fixedNow)
        assertEquals(13L, numericTiming.retryAfterSeconds)
        assertNull(numericTiming.quotaResetAt)

        val date = buildResponse(headers = mapOf("Retry-After" to "Fri, 11 Dec 2026 10:15:00 GMT"))
        val dateTiming = parseRateLimitTiming(date, null, fixedNow)
        assertEquals(900L, dateTiming.retryAfterSeconds)
        assertEquals("2026-12-11T10:15:00Z", dateTiming.quotaResetAt)
    }

    @Test
    fun parsesOpenAiRateLimitResetDurationsAndEpochHeaders() {
        val duration = buildResponse(headers = mapOf("x-ratelimit-reset-requests" to "1m30s"))
        assertEquals(90L, parseRateLimitTiming(duration, null, fixedNow).retryAfterSeconds)

        val millis = buildResponse(headers = mapOf("x-ratelimit-reset-tokens" to "600ms"))
        assertEquals(1L, parseRateLimitTiming(millis, null, fixedNow).retryAfterSeconds)

        val epochSec = Instant.parse("2026-12-11T11:00:00Z").epochSecond.toString()
        val epoch = buildResponse(headers = mapOf("x-ratelimit-reset" to epochSec))
        val epochTiming = parseRateLimitTiming(epoch, null, fixedNow)
        assertEquals("2026-12-11T11:00:00Z", epochTiming.quotaResetAt)
        assertEquals(3600L, epochTiming.retryAfterSeconds)
    }

    @Test
    fun parsesGoogleErrorInfoMetadataAndRetryInfo() {
        val body = """
            {
              "error": {
                "code": 429,
                "status": "RESOURCE_EXHAUSTED",
                "message": "secret upstream text",
                "details": [
                  {
                    "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                    "reason": "QUOTA_EXCEEDED",
                    "metadata": {
                      "quotaResetTimeStamp": "2026-12-11T13:30:00Z",
                      "quotaResetDelay": "3h30m"
                    }
                  },
                  {
                    "@type": "type.googleapis.com/google.rpc.RetryInfo",
                    "retryDelay": "45s"
                  }
                ]
              }
            }
        """.trimIndent()
        val root = Json.parseToJsonElement(body) as JsonObject
        val timing = parseRateLimitTiming(buildResponse(body = body), root, fixedNow)
        assertEquals("2026-12-11T13:30:00Z", timing.quotaResetAt)
        assertEquals(12_600L, timing.retryAfterSeconds)
    }

    @Test
    fun rejectsArbitraryStringsInHeadersAndMetadata() {
        val body = """
            {
              "error": {
                "code": 429,
                "details": [
                  {
                    "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                    "metadata": {
                      "quotaResetTimeStamp": "secret-not-a-timestamp",
                      "quotaResetDelay": "soon"
                    }
                  },
                  {
                    "@type": "type.googleapis.com/google.rpc.RetryInfo",
                    "retryDelay": "secret-delay"
                  }
                ]
              }
            }
        """.trimIndent()
        val response = buildResponse(
            body = body,
            headers = mapOf(
                "Retry-After" to "secret-header",
                "x-ratelimit-reset-requests" to "not-a-duration",
            ),
        )
        val timing = parseRateLimitTiming(response, Json.parseToJsonElement(body) as JsonObject, fixedNow)
        assertNull(timing.retryAfterSeconds)
        assertNull(timing.quotaResetAt)
    }
}
