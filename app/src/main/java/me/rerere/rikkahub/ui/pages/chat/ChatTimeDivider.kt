package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toJavaLocalDate

internal const val IMESSAGE_TIME_DIVIDER_GAP_SECONDS = 30 * 60L

internal fun shouldShowImessageTimeDivider(
    previousCreatedAt: LocalDateTime?,
    currentCreatedAt: LocalDateTime,
    timeZone: TimeZone = TimeZone.currentSystemDefault(),
): Boolean = previousCreatedAt == null ||
    (currentCreatedAt.toInstant(timeZone) - previousCreatedAt.toInstant(timeZone)).inWholeSeconds >= IMESSAGE_TIME_DIVIDER_GAP_SECONDS

internal fun formatImessageTimeDivider(createdAt: LocalDateTime, now: LocalDateTime): String {
    val time = "${createdAt.hour.toString().padStart(2, '0')}:${createdAt.minute.toString().padStart(2, '0')}"
    val date = createdAt.date.toJavaLocalDate()
    val today = now.date.toJavaLocalDate()
    return when {
        date == today -> time
        date == today.minusDays(1) -> "昨天 $time"
        createdAt.year == now.year -> "${date.monthValue}月${date.dayOfMonth}日 $time"
        else -> "${createdAt.year}年${date.monthValue}月${date.dayOfMonth}日 $time"
    }
}

@Composable
internal fun ChatTimeDivider(label: String) {
    Box(Modifier.fillMaxWidth().padding(vertical = 2.dp), contentAlignment = Alignment.Center) {
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f))
    }
}
