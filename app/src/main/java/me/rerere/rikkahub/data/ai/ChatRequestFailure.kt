package me.rerere.rikkahub.data.ai

import me.rerere.common.http.privateFailureStatusCode
import me.rerere.common.http.safeUpstreamCode
import me.rerere.common.http.upstreamErrorMessage
import me.rerere.ai.util.AudioEncodingException
import me.rerere.ai.util.HttpException
import me.rerere.common.http.AudioInputError
import me.rerere.common.http.PrivateHttpFailure
import me.rerere.ai.util.ProviderResponseParseException
import me.rerere.rikkahub.data.ai.transformers.OcrFailureException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal fun Throwable.audioInputExplanation(): String? {
    val causes = causeChain()
    val status = causes.filterIsInstance<HttpException>().firstNotNullOfOrNull { it.statusCode }
        ?: privateFailureStatusCode(this)
    if (status != null && status !in setOf(400, 415, 422)) return null
    return causes.firstNotNullOfOrNull { cause ->
        val error = when (cause) {
            is VoiceCallAudioInputException, is AudioEncodingException -> return@firstNotNullOfOrNull cause.message
            is HttpException -> cause.audioInputError
            is PrivateHttpFailure -> cause.audioInputError
            else -> null
        }
        when (error) {
            AudioInputError.UNSUPPORTED -> "当前接口不支持该模型的原声音频输入。"
            AudioInputError.TOO_LARGE -> "接口收到的音频过长或过大，请缩短录音或减少对话中的音频后重试。"
            AudioInputError.INVALID_FORMAT -> "接口无法解码音频，请检查文件并尝试 WAV 或 MP3 格式。"
            null -> null
        }
    }
}

fun Throwable.chatErrorExplanation(): String {
    audioInputExplanation()?.let { return it }
    val causes = causeChain()
    val rateLimitInfo = extractRateLimitFailureInfo()
    val status = causes.filterIsInstance<HttpException>().firstNotNullOfOrNull { it.statusCode }
        ?: privateFailureStatusCode(this)
    val providerFailure = causes.filterIsInstance<HttpException>()
        .firstNotNullOfOrNull { it.chatProviderErrorExplanation(rateLimitInfo, status) }
    val rateLimitHint = formatRateLimitRetryHint(
        retryAfterSeconds = rateLimitInfo.retryAfterSeconds,
        quotaResetAt = rateLimitInfo.quotaResetAt,
        explicitUnknownWhenMissing = status == 429,
    )
    val explanation = when {
        this is EmptyAssistantResponseException -> message.orEmpty()
        causes.filterIsInstance<OcrFailureException>().firstOrNull() != null ->
            causes.filterIsInstance<OcrFailureException>().first().userMessage()
        providerFailure != null -> providerFailure
        status == 400 -> "接口拒绝了本次请求（HTTP 400），请查看接口错误详情。"
        status == 401 -> "接口身份验证失败，请检查 API 密钥或账号登录状态。"
        status == 403 -> "接口拒绝了访问（HTTP 403），请检查账号及模型权限。"
        status == 404 -> "接口地址或请求资源未找到（HTTP 404），请检查服务地址和模型设置。"
        status == 408 -> "服务端报告请求超时（HTTP 408），你可以稍后手动重试。"
        status == 413 -> "本次请求过大，请减少上下文或附件后重试。"
        status == 429 -> appendRateLimitHint(
            "请求受到接口限流或额度限制（HTTP 429），请检查账号用量或稍后重试。",
            rateLimitHint,
        )
        status != null && status in 500..599 -> "服务端返回 HTTP $status 错误，具体内部原因无法从状态码确认。"
        status != null -> "接口返回 HTTP $status，具体原因无法从状态码确认。"
        causes.any { it is SocketTimeoutException } -> "请求超时；无法仅据此确认超时发生在哪个网络阶段。"
        causes.any { it is UnknownHostException } -> "无法解析接口域名，请检查接口地址和网络连接。"
        causes.any { it is SSLException } -> "无法建立安全连接，请检查接口证书和网络环境。"
        causes.any { it is IOException } -> "请求 I/O 阶段失败；具体原因无法确认。"
        causes.any { it is ProviderResponseParseException } -> "模型响应解析失败；上游返回的数据不符合可识别格式。"
        causes.any { it is HttpException } -> "接口报告请求失败，具体原因无法确认。"
        else -> "本次操作未能完成，具体原因无法确认。"
    }
    if (providerFailure != null || status == null) return explanation
    val numeric = causes.filterIsInstance<HttpException>().firstNotNullOfOrNull { safeUpstreamCode(it.providerCode) }
    return if (numeric != null && numeric != status.toString()) "$explanation（错误码 $numeric）" else explanation
}

private fun HttpException.chatProviderErrorExplanation(
    rateLimitInfo: RateLimitFailureInfo,
    httpStatus: Int?,
): String? {
    val code = safeUpstreamCode(providerCode)
    val type = safeUpstreamCode(googleErrorReason) ?: safeUpstreamCode(providerStatus) ?: safeUpstreamCode(providerType)
    if (!miniMaxError && httpStatus != null && type == null && code?.toLongOrNull() != null) return null
    val message = upstreamErrorMessage(code, type, miniMaxError, httpStatus) ?: return null
    val rateLimitHint = formatRateLimitRetryHint(
        retryAfterSeconds = rateLimitInfo.retryAfterSeconds,
        quotaResetAt = rateLimitInfo.quotaResetAt,
        explicitUnknownWhenMissing = httpStatus == 429,
    )
    return if (httpStatus == 429 || rateLimitInfo.retryAfterSeconds != null || rateLimitInfo.quotaResetAt != null) {
        appendRateLimitHint(message, rateLimitHint)
    } else message
}

private fun Throwable.causeChain(): Sequence<Throwable> = sequence {
    val visited = mutableSetOf<Throwable>()
    var current: Throwable? = this@causeChain
    while (current != null && visited.add(current)) {
        yield(current)
        current = current.cause
    }
}
