package me.rerere.common.http

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Headers
import okhttp3.Response
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil

data class RateLimitTiming(
    val retryAfterSeconds: Long? = null,
    val quotaResetAt: String? = null,
) {
    fun mergeWith(fallback: RateLimitTiming): RateLimitTiming = RateLimitTiming(
        retryAfterSeconds = retryAfterSeconds ?: fallback.retryAfterSeconds,
        quotaResetAt = quotaResetAt ?: fallback.quotaResetAt,
    )
}

fun parseRateLimitTimingFromHeaders(
    headers: Headers,
    nowMillis: Long = System.currentTimeMillis(),
): RateLimitTiming {
    val retryAfter = parseRetryAfterHeader(headers["Retry-After"], nowMillis)
    val rateLimitReset = RATE_LIMIT_RESET_HEADERS.asSequence()
        .mapNotNull { name -> parseRateLimitResetValue(headers[name], nowMillis) }
        .fold(RateLimitTiming()) { acc, next -> acc.mergeWith(next) }
    return retryAfter.mergeWith(rateLimitReset)
}

fun parseRateLimitTimingFromJson(
    root: JsonObject?,
    nowMillis: Long = System.currentTimeMillis(),
): RateLimitTiming {
    if (root == null) return RateLimitTiming()
    val error = root["error"] as? JsonObject ?: root
    val details = (error["details"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    var errorInfoTiming = RateLimitTiming()
    var retryInfoSeconds: Long? = null
    for (detail in details) {
        when (detail.stringValue("@type")) {
            "type.googleapis.com/google.rpc.ErrorInfo" -> {
                val metadata = detail["metadata"] as? JsonObject ?: continue
                val resetAt = ERROR_INFO_RESET_KEYS.firstNotNullOfOrNull { key ->
                    parseAbsoluteTimestamp(metadata.stringValue(key))
                }
                val delaySeconds = ERROR_INFO_DELAY_KEYS.firstNotNullOfOrNull { key ->
                    parseDurationSeconds(metadata.stringValue(key))
                } ?: resetAt?.let { secondsUntil(it, nowMillis) }
                errorInfoTiming = errorInfoTiming.mergeWith(
                    RateLimitTiming(
                        retryAfterSeconds = delaySeconds,
                        quotaResetAt = resetAt,
                    ),
                )
            }

            "type.googleapis.com/google.rpc.RetryInfo" -> {
                if (retryInfoSeconds == null) {
                    retryInfoSeconds = parseDurationSeconds(detail.stringValue("retryDelay"))
                }
            }
        }
    }

    return errorInfoTiming.mergeWith(RateLimitTiming(retryAfterSeconds = retryInfoSeconds))
}

fun parseRateLimitTiming(
    response: Response,
    root: JsonObject?,
    nowMillis: Long = System.currentTimeMillis(),
): RateLimitTiming {
    if (response.isSuccessful) return RateLimitTiming()
    val fromJson = parseRateLimitTimingFromJson(root, nowMillis)
    val fromHeaders = parseRateLimitTimingFromHeaders(response.headers, nowMillis)
    val merged = fromJson.mergeWith(fromHeaders)
    if (merged.retryAfterSeconds != null || merged.quotaResetAt == null) return merged
    return merged.copy(retryAfterSeconds = secondsUntil(merged.quotaResetAt, nowMillis))
}

private fun parseRetryAfterHeader(raw: String?, nowMillis: Long): RateLimitTiming {
    val value = raw?.trim()?.takeIf { it.length in 1..64 } ?: return RateLimitTiming()
    value.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { seconds ->
        return RateLimitTiming(retryAfterSeconds = ceil(seconds).toLong().takeIf { it > 0L })
    }
    val instant = runCatching {
        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
    }.getOrNull() ?: return RateLimitTiming()
    val iso = instant.toString()
    return RateLimitTiming(
        retryAfterSeconds = secondsUntil(iso, nowMillis),
        quotaResetAt = iso,
    )
}

private fun parseRateLimitResetValue(raw: String?, nowMillis: Long): RateLimitTiming {
    val value = raw?.trim()?.takeIf { it.length in 1..64 } ?: return RateLimitTiming()
    parseAbsoluteTimestamp(value)?.let { iso ->
        return RateLimitTiming(
            retryAfterSeconds = secondsUntil(iso, nowMillis),
            quotaResetAt = iso,
        )
    }
    parseDurationSeconds(value)?.let { seconds ->
        return RateLimitTiming(retryAfterSeconds = seconds)
    }
    value.toLongOrNull()?.takeIf { it in 1L..MAX_RELATIVE_RESET_SECONDS }?.let { seconds ->
        return RateLimitTiming(retryAfterSeconds = seconds)
    }
    return RateLimitTiming()
}

private fun parseAbsoluteTimestamp(raw: String?): String? {
    val value = raw?.trim()?.takeIf { it.length in 1..64 } ?: return null
    value.toLongOrNull()?.let { epoch ->
        val instant = when (epoch) {
            in 1_000_000_000L..99_999_999_999L -> runCatching { Instant.ofEpochSecond(epoch) }.getOrNull()
            in 1_000_000_000_000L..99_999_999_999_999L -> runCatching { Instant.ofEpochMilli(epoch) }.getOrNull()
            else -> null
        }
        return instant?.toString()
    }
    runCatching { Instant.parse(value) }.getOrNull()?.let { return it.toString() }
    runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()?.let { return it.toString() }
    runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }
        .getOrNull()?.let { return it.toString() }
    return null
}

private fun parseDurationSeconds(raw: String?): Long? {
    val value = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.length in 1..64 } ?: return null
    if (!DURATION_WHOLE_PATTERN.matches(value)) return null
    var totalMillis = 0.0
    var matchedAny = false
    for (match in DURATION_TOKEN_PATTERN.findAll(value)) {
        val amount = match.groupValues[1].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val unit = match.groupValues[2]
        val factorMillis = when (unit) {
            "d" -> 86_400_000.0
            "h" -> 3_600_000.0
            "m" -> 60_000.0
            "s" -> 1_000.0
            "ms" -> 1.0
            else -> return null
        }
        totalMillis += amount * factorMillis
        matchedAny = true
    }
    if (!matchedAny || !totalMillis.isFinite() || totalMillis <= 0.0) return null
    val seconds = ceil(totalMillis / 1_000.0).toLong()
    return seconds.takeIf { it in 1L..MAX_RELATIVE_RESET_SECONDS }
}

private fun secondsUntil(isoTimestamp: String, nowMillis: Long): Long? {
    val targetMillis = runCatching { Instant.parse(isoTimestamp).toEpochMilli() }.getOrNull() ?: return null
    val deltaMillis = targetMillis - nowMillis
    if (deltaMillis <= 0L) return null
    return ceil(deltaMillis / 1_000.0).toLong().takeIf { it > 0L }
}

private fun JsonObject.stringValue(key: String): String? =
    (get(key) as? JsonPrimitive)?.contentOrNull

private val RATE_LIMIT_RESET_HEADERS = listOf(
    "x-ratelimit-reset-requests",
    "x-ratelimit-reset-tokens",
    "x-ratelimit-reset",
    "ratelimit-reset",
)
private val ERROR_INFO_RESET_KEYS = listOf("quotaResetTimeStamp", "quotaResetTimestamp", "resetTime")
private val ERROR_INFO_DELAY_KEYS = listOf("quotaResetDelay", "retryDelay")
private val DURATION_WHOLE_PATTERN = Regex("""^(?:\d+(?:\.\d+)?(?:ms|[dhms]))+$""")
private val DURATION_TOKEN_PATTERN = Regex("""(\d+(?:\.\d+)?)(ms|[dhms])""")
private const val MAX_RELATIVE_RESET_SECONDS = 31_536_000L
