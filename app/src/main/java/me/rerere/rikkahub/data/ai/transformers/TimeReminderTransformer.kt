package me.rerere.rikkahub.data.ai.transformers

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.Instant

private const val ANCHOR_SECONDS = 30 * 60L
private const val EXTRA_SILENCE_SECONDS = 10 * 60L
private val reminderTime = DateTimeFormatter.ofPattern("EEEE, uuuu-MM-dd HH:mm:ss", Locale.ENGLISH)

object TimeReminderTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (!ctx.assistant.enableTimeReminder) return messages
        return applyTimeReminder(messages)
    }
}

internal fun applyTimeReminder(messages: List<UIMessage>): List<UIMessage> {
    val zone = TimeZone.currentSystemDefault()
    var lastAnchor: Instant? = null
    var lastUser: Instant? = null
    return messages.mapIndexed { index, message ->
        if (message.role != MessageRole.USER) return@mapIndexed message

        val now = message.createdAt.toInstant(zone)
        fun elapsed(since: Instant?) = since?.takeIf { it <= now }?.let { (now - it).inWholeSeconds }

        val gap = elapsed(messages.getOrNull(index - 1)?.createdAt?.toInstant(zone))
        val userGap = elapsed(lastUser)
        val anchor = lastAnchor == null || (gap ?: 0) >= ANCHOR_SECONDS ||
            (elapsed(lastAnchor) ?: 0) >= ANCHOR_SECONDS
        val interval = if (lastUser == null || gap == null) "" else buildString {
            append(" (+${formatGap(gap)} since previous message")
            if (userGap != null && userGap >= ANCHOR_SECONDS && userGap - gap >= EXTRA_SILENCE_SECONDS) {
                append(", +${formatGap(userGap)} since user's last message")
            }
            append(")")
        }
        if (anchor) lastAnchor = now
        lastUser = now

        // 保留每轮发送时的尾标，避免下一轮或工具续调重写已缓存的历史前缀。
        val time = reminderTime.format(message.createdAt.toJavaLocalDateTime())
        message.copy(parts = buildList {
            if (anchor) add(UIMessagePart.Text("<time_anchor>$time$interval</time_anchor>\n"))
            addAll(message.parts)
            val suffix = if (anchor) "" else interval
            add(UIMessagePart.Text("\n<current_time>$time$suffix</current_time>"))
        })
    }
}

internal fun formatGap(seconds: Long): String {
    require(seconds >= 0)
    val minutes = seconds / 60
    val hours = minutes / 60
    return when {
        minutes == 0L -> "<1m"
        hours == 0L -> "${minutes}m"
        hours < 24 -> "${hours}h" + if (minutes % 60 == 0L) "" else " ${minutes % 60}m"
        else -> "${hours / 24}d" + if (hours % 24 == 0L) "" else " ${hours % 24}h"
    }
}
