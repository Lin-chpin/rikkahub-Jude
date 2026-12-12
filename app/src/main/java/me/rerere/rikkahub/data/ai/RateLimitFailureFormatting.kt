package me.rerere.rikkahub.data.ai

import me.rerere.ai.util.HttpException
import me.rerere.common.http.privateFailureQuotaResetAt
import me.rerere.common.http.privateFailureRetryAfterSeconds
import me.rerere.rikkahub.utils.formatQuotaResetTimeInShanghai

internal data class RateLimitFailureInfo(
    val retryAfterSeconds: Long? = null,
    val quotaResetAt: String? = null,
) {
    val hasTiming: Boolean get() = retryAfterSeconds != null || !quotaResetAt.isNullOrBlank()
}

internal fun Throwable.extractRateLimitFailureInfo(): RateLimitFailureInfo {
    var retryAfterSeconds: Long? = null
    var quotaResetAt: String? = null
    val seen = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && seen.add(current)) {
        if (current is HttpException) {
            if (retryAfterSeconds == null) retryAfterSeconds = current.retryAfterSeconds?.takeIf { it > 0L }
            if (quotaResetAt == null) quotaResetAt = current.quotaResetAt?.takeIf(String::isNotBlank)
        }
        current = current.cause
    }
    if (retryAfterSeconds == null) {
        retryAfterSeconds = privateFailureRetryAfterSeconds(this)?.takeIf { it > 0L }
    }
    if (quotaResetAt == null) {
        quotaResetAt = privateFailureQuotaResetAt(this)?.takeIf(String::isNotBlank)
    }
    return RateLimitFailureInfo(
        retryAfterSeconds = retryAfterSeconds,
        quotaResetAt = quotaResetAt,
    )
}

internal fun formatRateLimitRetryHint(
    retryAfterSeconds: Long?,
    quotaResetAt: String?,
    explicitUnknownWhenMissing: Boolean = false,
): String? {
    val normalizedSeconds = retryAfterSeconds?.takeIf { it > 0L }
    val normalizedResetAt = quotaResetAt?.trim()?.takeIf(String::isNotBlank)
    return when {
        normalizedResetAt != null -> {
            val formattedTime = formatQuotaResetTimeInShanghai(normalizedResetAt)
            val durationSuffix = normalizedSeconds?.let { "，约 ${formatRetryDurationZh(it)}后" }.orEmpty()
            "预计重置时间：$formattedTime（北京时间$durationSuffix）"
        }

        normalizedSeconds != null -> "约 ${formatRetryDurationZh(normalizedSeconds)}后重试"
        explicitUnknownWhenMissing -> "服务端未返回重置时间"
        else -> null
    }
}

internal fun appendRateLimitHint(baseMessage: String, hint: String?): String {
    if (hint.isNullOrBlank()) return baseMessage
    return "${baseMessage.removeSuffix("。")}；$hint。"
}

internal fun formatRetryDurationZh(totalSeconds: Long): String {
    val clamped = totalSeconds.coerceAtLeast(1L)
    val days = clamped / 86_400L
    val hours = (clamped % 86_400L) / 3_600L
    val minutes = (clamped % 3_600L) / 60L
    val seconds = clamped % 60L
    return when {
        days > 0L && hours > 0L -> "$days 天 $hours 小时"
        days > 0L -> "$days 天"
        hours > 0L && minutes > 0L -> "$hours 小时 $minutes 分钟"
        hours > 0L -> "$hours 小时"
        minutes > 0L && seconds > 0L -> "$minutes 分钟 $seconds 秒"
        minutes > 0L -> "$minutes 分钟"
        else -> "$seconds 秒"
    }
}
