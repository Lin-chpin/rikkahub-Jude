package me.rerere.rikkahub.data.ai

import me.rerere.ai.util.HttpException
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.ProviderResponseParseException
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test

class ChatRequestFailureTest {
    @Test
    fun distinguishesAudioFromOtherRequestFailuresWithoutShowingRawProviderText() {
        fun failure(code: String, status: Int = 400) = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"error":{"code":"$code","message":"secret"}}"""
        ).parseErrorDetail(status)
        assertTrue(failure("audio_too_large").chatErrorExplanation().contains("缩短录音"))
        val invalid = failure("invalid_audio_format", 415).chatErrorExplanation()
        assertTrue("格式" in invalid && "secret" !in invalid)
        assertNull(failure("invalid_argument").audioInputExplanation())
        assertNull(failure("audio_input_not_supported", 401).audioInputExplanation())
        assertEquals("转写失败", VoiceCallAudioInputException("转写失败").chatErrorExplanation())
    }

    @Test
    fun upstreamCodesRetainChineseMeaningWithoutExposingFreeText() {
        fun hint(body: String) = IOException("wrapped", kotlinx.serialization.json.Json.parseToJsonElement(body)
            .parseErrorDetail()).chatErrorExplanation()
        val mini = hint("""{"base_resp":{"status_code":2054,"status_msg":"secret"}}""")
        assertTrue("音色不存在" in mini && "2054" in mini && "secret" !in mini)
        val other = hint("""{"error":{"code":2054}}""")
        assertTrue("2054" in other && "音色" !in other && "上游" in other)
        val google = hint("""{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"secret"}}""")
        assertTrue("请求参数" in google && "secret" !in google)
        val unsafe = hint("""{"error":{"code":"sk-private-token","message":"secret"}}""")
        assertTrue("private" !in unsafe && "secret" !in unsafe)
        assertTrue("音色不存在" in hint("""{"detail":{"status":"voice_not_found"}}"""))
    }


    @Test
    fun `HTTP errors have Chinese explanations while original detail survives`() {
        val error = HttpException("upstream quota limit exceeded", 429)
        assertTrue(error.chatErrorExplanation().contains("限流或额度"))
        assertEquals("upstream quota limit exceeded", error.message)
        assertTrue(HttpException("Unauthorized", 401).chatErrorExplanation().contains("身份验证"))
        assertTrue(HttpException("Forbidden", 403).chatErrorExplanation().contains("拒绝了访问"))
        assertTrue(HttpException("Not Found", 404).chatErrorExplanation().contains("请求资源未找到"))
        assertTrue(Exception("Failed to get response: 503 temporary error").chatErrorExplanation().contains("具体原因无法确认"))
        assertTrue(HttpException("opaque", statusCode = 422).chatErrorExplanation()
            .contains("接口返回 HTTP 422"))
        assertTrue(HttpException("Provider reported an error").chatErrorExplanation()
            .contains("接口报告请求失败"))
        assertTrue(HttpException("opaque", providerCode = "rate_limit_exceeded")
            .chatErrorExplanation().contains("限流"))
        assertTrue(HttpException("opaque", providerType = "rate_limit_error")
            .chatErrorExplanation().contains("限流"))
        assertTrue(HttpException("opaque", providerCode = "PROHIBITED_CONTENT")
            .chatErrorExplanation().contains("内容策略拒绝"))
        assertTrue(HttpException("opaque", providerCode = "content_policy_violation")
            .chatErrorExplanation().contains("内容策略拒绝"))
        assertTrue(HttpException("opaque", providerCode = "context_length_exceeded")
            .chatErrorExplanation().contains("超过了模型或服务限制"))
        assertTrue(HttpException("opaque", providerCode = "server_error")
            .chatErrorExplanation().contains("接口报告服务端错误"))
        assertTrue(HttpException("opaque", statusCode = 401, providerCode = "payment_issue")
            .chatErrorExplanation().contains("额度或付款"))
        assertTrue(
            HttpException(
                "bad error body",
                statusCode = 401,
                cause = ProviderResponseParseException("parse failed", IllegalArgumentException()),
            ).chatErrorExplanation().contains("身份验证失败"),
        )
    }

    @Test
    fun `interruption does not claim client or server fault`() {
        val explanation = IOException("SSE stream closed before [DONE]").chatErrorExplanation()
        assertTrue(explanation.contains("I/O 阶段失败"))
        assertFalse(explanation.contains("客户端故障"))
        assertFalse(explanation.contains("服务端故障"))
        assertTrue(SocketTimeoutException("timed out").chatErrorExplanation().contains("无法仅据此确认"))
        assertTrue(ProviderResponseParseException("invalid response", IllegalArgumentException())
            .chatErrorExplanation().contains("响应解析失败"))
        assertTrue(
            HttpException(
                "bad error body",
                statusCode = 401,
                cause = ProviderResponseParseException("parse failed", IllegalArgumentException()),
            ).chatErrorExplanation().contains("身份验证失败"),
        )
        assertEquals(
            "本次操作未能完成，具体原因无法确认。",
            IllegalStateException("没有配置模型").chatErrorExplanation(),
        )
        assertTrue(Exception("opaque English failure").chatErrorExplanation().contains("具体原因无法确认"))
    }

    @Test
    fun `429 explanations append Beijing reset time, countdown, or unknown notice`() {
        val withReset = HttpException(
            "opaque",
            statusCode = 429,
            retryAfterSeconds = 1800L,
            quotaResetAt = "2026-12-11T13:00:00Z",
        ).chatErrorExplanation()
        assertTrue(withReset.contains("2026-12-11 21:00:00"))
        assertTrue(withReset.contains("30 分钟"))

        val withDelayOnly = HttpException("opaque", statusCode = 429, retryAfterSeconds = 45L).chatErrorExplanation()
        assertTrue(withDelayOnly.contains("约 45 秒后重试"))

        val withoutTiming = HttpException("opaque", statusCode = 429).chatErrorExplanation()
        assertTrue(withoutTiming.contains("服务端未返回重置时间"))
    }
}
