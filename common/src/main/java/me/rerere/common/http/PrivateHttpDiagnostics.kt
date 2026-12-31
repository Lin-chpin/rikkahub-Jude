package me.rerere.common.http

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Response
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

class PrivateHttpFailure internal constructor(
    val statusCode: Int,
    val diagnosticDetail: String,
    val retryAfterSeconds: Long? = null,
    val quotaResetAt: String? = null,
    val audioInputError: AudioInputError? = null,
) : Exception("Private request failed: $diagnosticDetail")

enum class AudioInputError { UNSUPPORTED, TOO_LARGE, INVALID_FORMAT }

// Classify before discarding the response text. A bad recording must never trigger an ASR retry.
fun JsonObject.audioInputError(): AudioInputError? {
    val error = this["error"] as? JsonObject ?: this["detail"] as? JsonObject ?: this
    val codes = listOfNotNull(error.text("code"), error.text("type"), error.text("status")).map { it.lowercase() }
    if (codes.any(nonInputFailure::containsMatchIn)) return null
    if (codes.any(oversizedAudioCodes::contains)) return AudioInputError.TOO_LARGE
    if (codes.any(invalidAudioCodes::contains)) return AudioInputError.INVALID_FORMAT
    val message = (error.text("message") ?: text("detail") ?: text("error")).orEmpty().trim().lowercase()
    if (message.contains("audio format") || message.contains("audio file format") ||
        ("audio" in message && audioFileFailure.containsMatchIn(message))
    ) return AudioInputError.INVALID_FORMAT
    val param = error.text("param")?.lowercase()
    if (!param.isNullOrBlank() && !audioInputParam.matches(param)) return null
    if (audioConstraint.containsMatchIn(message)) return null
    return when {
        codes.any(unsupportedAudioCodes::contains) || unsupportedAudioInput.containsMatchIn(message) ->
            AudioInputError.UNSUPPORTED
        param != "model" && rejectedAudioPart.matches(message) -> AudioInputError.UNSUPPORTED
        else -> null
    }
}

private val nonInputFailure = Regex(
    """auth|permission|api_key|forbidden|quota|rate_limit|billing|balance|^(?:401|403|429|5\d\d)$""",
)
private val oversizedAudioCodes = setOf("audio_too_large", "audio_too_long", "audio_duration_exceeded")
private val invalidAudioCodes = setOf(
    "invalid_audio", "invalid_audio_format", "unsupported_audio_format", "audio_decode_error",
)
private val unsupportedAudioCodes = setOf(
    "unsupported_audio_input", "audio_input_not_supported", "model_does_not_support_audio",
)
private const val CONTENT_PART = """(?:messages|input)(?:\[\d+]|\.\d+)\.content(?:\[\d+]|\.\d+)?(?:\.type)?"""
private val audioInputParam = Regex("""model|input_audio|messages|input|$CONTENT_PART""")
private val audioConstraint = Regex(
    """\b(?:role|assistant|system|developer|tool|formats?|codec|size|duration|too large|too long|""" +
        """wav|mp3|mpeg|mp4|m4a|aac|opus|ogg|pcm|flac|webm|base64|decoding|sample rate)\b|input_audio\.\w""" +
        """|格式|编码|损坏|采样率|大小|时长""",
)
private val audioFileFailure = Regex(
    """\b(?:invalid|corrupt(?:ed)?|malformed|damaged|truncated) (?:audio |wav |mp3 |m4a |ogg |webm )?(?:file|header|data)\b""" +
        """|\b(?:failed to|cannot|could not) decode (?:the )?audio\b""",
)

// Some compatible APIs reject the content part during JSON deserialization, before model validation.
// Only accept a text-based alternative list for this field. Other enums may also reject "input_audio".
private val rejectedAudioPart = Regex(
    """(?:failed to deserialize the json body into the target type: )?(?:$CONTENT_PART: )?""" +
        """(?:unknown variant [`'"]input_audio[`'"], expected (?:one of )?|""" +
        """invalid value: [`'"]input_audio[`'"]\. supported values are: )""" +
        """[`'"]text[`'"](?:(?:, (?:or )?| or )[`'"](?:image_url|file|video_url)[`'"]){0,3}""" +
        """(?: at line \d+ column \d+)?[.!]?""",
)

// A colon or comma can introduce a constraint on just this recording, not a model capability.
private val unsupportedAudioInput = Regex(
    """\b(?:audio inputs?|input_audio|audio modality) (?:is |are )?not supported\b(?: by (?:this|the selected) model)?(?:[.!]|$)""" +
        """|\bmodel (?:does not|doesn't|cannot) (?:support|accept) (?:audio inputs?|input_audio|audio)(?:[.!]|$)""" +
        """|^(?:unsupported (?:input_audio|audio input)|audio input is unsupported)[.!]?$""" +
        """|模型不支持(?:音频输入|输入音频|原声音频|音频)(?:[。！]|$|[，,](?:仅|只)支持(?:文本|文字|图片))""",
)

fun privateFailureDiagnosticDetail(error: Throwable): String? = privateHttpFailureCause(error)?.diagnosticDetail

fun privateFailureStatusCode(error: Throwable): Int? = privateHttpFailureCause(error)?.statusCode

fun privateFailureRetryAfterSeconds(error: Throwable): Long? = privateHttpFailureCause(error)?.retryAfterSeconds

fun privateFailureQuotaResetAt(error: Throwable): String? = privateHttpFailureCause(error)?.quotaResetAt

private fun privateHttpFailureCause(error: Throwable): PrivateHttpFailure? {
    val seen = mutableSetOf<Throwable>()
    var current: Throwable? = error
    while (current != null && seen.add(current)) {
        if (current is PrivateHttpFailure) return current
        current = current.cause
    }
    return null
}

/** Only protocol fields with known meanings survive; free-form messages may echo private input. */
fun privateHttpFailureDetails(response: Response, nowMillis: Long = System.currentTimeMillis()): String =
    extractPrivateHttpFailureInfo(response, nowMillis).diagnosticDetail

internal data class PrivateHttpFailureInfo(
    val diagnosticDetail: String,
    val rateLimitTiming: RateLimitTiming,
    val audioInputError: AudioInputError?,
)

internal fun extractPrivateHttpFailureInfo(
    response: Response,
    nowMillis: Long = System.currentTimeMillis(),
): PrivateHttpFailureInfo {
    var parsedRoot: JsonObject? = null
    val detail = buildList {
        add("http_status=${response.code}")
        if (response.isSuccessful) return@buildList
        val retryAfter = response.header("Retry-After")
        val retrySeconds = retryAfter?.nonNegativeNumber() ?: retryAfter?.let {
            runCatching {
                ((ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - nowMillis)
                    .coerceAtLeast(0) / 1000.0).toString()
            }.getOrNull()
        }
        retrySeconds?.let { add("retry_after_seconds=$it") }
        listOf("limit-requests", "remaining-requests", "limit-tokens", "remaining-tokens").forEach { field ->
            response.header("x-ratelimit-$field")?.toLongOrNull()?.takeIf { it >= 0 }?.let {
                add("${field.replace('-', '_')}=$it")
            }
        }
        val body = runCatching { response.peekBody(64 * 1024L).string() }.getOrNull()
        val root = body?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        parsedRoot = root
        if (root == null) {
            add("error_body=${if (body.isNullOrBlank()) "empty_or_unavailable" else "unrecognized"}")
            return@buildList
        }
        val error = root["error"] as? JsonObject ?: root
        listOf("status", "code", "type").forEach { field ->
            error.text(field)?.let { value ->
                val normalized = value.uppercase(Locale.ROOT)
                val safe = normalized.takeIf { it in SAFE_ERROR_CODES }
                    ?: value.toIntOrNull()?.takeIf { it in 100..599 }?.toString()
                    ?: "unrecognized"
                add("provider_$field=$safe")
            }
        }
        val details = (error["details"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        details.filter { it.text("@type") == "type.googleapis.com/google.rpc.ErrorInfo" }.forEach {
            it.text("reason")?.uppercase(Locale.ROOT)?.takeIf { reason -> reason in SAFE_ERROR_CODES }
                ?.let { reason -> add("provider_reason=$reason") }
        }
        details.filter { it.text("@type") == "type.googleapis.com/google.rpc.RetryInfo" }.forEach {
            it.text("retryDelay")?.takeIf { delay -> delay.endsWith('s') }
                ?.dropLast(1)?.nonNegativeNumber()?.let { delay -> add("provider_retry_seconds=$delay") }
        }
        val quotas = details.filter { it.text("@type") == "type.googleapis.com/google.rpc.QuotaFailure" }
            .flatMap { (it["violations"] as? JsonArray).orEmpty() }.filterIsInstance<JsonObject>()
            .map { violation ->
                val metric = listOfNotNull(violation.text("quotaId"), violation.text("quotaMetric"))
                    .joinToString("").lowercase(Locale.ROOT).filter(Char::isLetter)
                val resource = when {
                    "inputtoken" in metric -> "input_tokens"
                    "outputtoken" in metric -> "output_tokens"
                    "token" in metric -> "tokens"
                    "request" in metric -> "requests"
                    else -> "unknown_resource"
                }
                val window = when {
                    "perminute" in metric -> "per_minute"
                    "perday" in metric -> "per_day"
                    "perhour" in metric -> "per_hour"
                    else -> "unknown_window"
                }
                "${resource}_${window}" + if ("freetier" in metric) "_free_tier" else ""
            }.distinct()
        if (quotas.isNotEmpty()) add("quota=${quotas.joinToString(",")}")
    }.joinToString(" ")
    val timing = parseRateLimitTiming(response, parsedRoot, nowMillis)
    return PrivateHttpFailureInfo(
        diagnosticDetail = detail,
        rateLimitTiming = timing,
        audioInputError = parsedRoot?.audioInputError(),
    )
}

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

private fun String.nonNegativeNumber(): String? = takeIf { length <= 64 }
    ?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.toString()

private val SAFE_ERROR_CODES = setOf(
    "RESOURCE_EXHAUSTED", "RATE_LIMIT_EXCEEDED", "RATE_LIMIT_ERROR", "RATE_LIMITED", "TOO_MANY_REQUESTS",
    "QUOTA_EXCEEDED", "INSUFFICIENT_QUOTA", "INSUFFICIENT_BALANCE", "BILLING_HARD_LIMIT_REACHED",
    "RPM_LIMIT_EXCEEDED", "TPM_LIMIT_EXCEEDED", "RPD_LIMIT_EXCEEDED", "TOKEN_LIMIT_EXCEEDED",
    "OVERLOADED_ERROR", "SERVER_ERROR", "API_ERROR", "INTERNAL", "INTERNAL_ERROR", "UNAVAILABLE",
    "DEADLINE_EXCEEDED", "PERMISSION_DENIED", "UNAUTHENTICATED", "AUTHENTICATION_ERROR", "INVALID_API_KEY",
    "INVALID_ARGUMENT", "INVALID_REQUEST_ERROR", "FAILED_PRECONDITION", "NOT_FOUND", "NOT_FOUND_ERROR",
    "INSUFFICIENT_USER_QUOTA", "INSUFFICIENT_CHANNEL_QUOTA", "NEW_API_ERROR", "ONE_API_ERROR", "NO_AVAILABLE_CHANNEL",
)
