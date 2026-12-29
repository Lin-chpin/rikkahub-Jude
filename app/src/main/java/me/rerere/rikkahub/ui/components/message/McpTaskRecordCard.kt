package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.rikkahub.data.mcp.cacheHitPercent
import me.rerere.rikkahub.data.mcp.toolActionPreview
import me.rerere.rikkahub.ui.theme.LocalLiquidGlass
import me.rerere.rikkahub.ui.theme.liquidGlassChrome
import java.util.Locale

internal fun McpTaskRecord.mcpTaskTitle() = buildString {
    append("后台任务 · ").append(serverName)
    sessionTitle?.takeIf { it.isNotBlank() }?.let { append("（$it）") }
}

@Composable
internal fun McpTaskRecordCard(
    record: McpTaskRecord,
    modifier: Modifier,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    val glass = LocalLiquidGlass.current.enabled
    val shape = RoundedCornerShape(14.dp)
    val colors = MaterialTheme.colorScheme
    val accent = if (record.active) colors.primary else colors.onSurfaceVariant
    Surface(
        shape = shape,
        color = if (glass) Color.Transparent else colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, accent.copy(alpha = if (record.active) 0.22f else 0.12f)),
        modifier = modifier.fillMaxWidth()
            .then(if (glass) Modifier.liquidGlassChrome(shape) else Modifier)
            .combinedClickable(
                role = Role.Button,
                onClickLabel = "查看每步记录",
                onLongClickLabel = "删除后台任务记录",
                onClick = onOpen,
                onLongClick = onDelete,
            ),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    HugeIcons.LeftToRightListBullet, contentDescription = null, tint = accent,
                    modifier = Modifier.size(28.dp).background(accent.copy(alpha = 0.12f), RoundedCornerShape(9.dp)).padding(5.dp),
                )
                Text(
                    record.mcpTaskTitle(), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Row(
                    Modifier.background(accent.copy(alpha = 0.12f), CircleShape).padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (record.active) RunningIndicator()
                    Text(if (record.active) "运行中" else "已结束", color = accent, style = MaterialTheme.typography.labelSmall)
                }
                Icon(HugeIcons.ArrowDown01, null, Modifier.size(16.dp).rotate(-90f), tint = colors.onSurfaceVariant)
            }
            TaskUsageLine(record)
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
            val latest = record.steps.lastOrNull()
            val preview = when {
                !record.active -> "过程记忆已独立归档（不覆盖滚动摘要）· 点击查看每步记录"
                latest == null -> record.rollingNotes.lastOrNull() ?: "等待新进展…"
                latest.toolName != null -> "最新动作：${latest.toolName} · ${latest.toolActionPreview()}"
                else -> "AI 发言：${latest.summaryText}"
            }
            Text(
                preview, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

internal fun formatCompactTokenCount(count: Long): String = when {
    count >= 1_000_000L -> String.format(Locale.ROOT, "%.2fM", count / 1_000_000.0)
    count >= 1_000L -> String.format(Locale.ROOT, "%.1fK", count / 1_000.0)
    else -> count.toString()
}

@Composable
private fun TaskUsageLine(record: McpTaskRecord) {
    var now by remember(record.taskId) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(record.active, record.startedAtMs) {
        while (record.active) {
            now = System.currentTimeMillis()
            delay(60_000L - (now - record.startedAtMs).coerceAtLeast(0) % 60_000L)
        }
    }
    val minutes = ((record.endedAtMs ?: now) - record.startedAtMs).coerceAtLeast(0) / 60_000L
    val elapsed = when {
        minutes >= 60 -> "${minutes / 60}h ${minutes % 60}m"
        minutes > 0 -> "${minutes}m"
        else -> "不足 1 分钟"
    }
    val tokens = formatCompactTokenCount(record.totalTokens)
    Text(
        "${record.toolCallCount} 次工具动作 · $elapsed · $tokens tokens (缓存 ${record.cacheHitPercent}%)",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun RunningIndicator() {
    val bright = MaterialTheme.colorScheme.surface.luminance() > 0.5f
    val pulse = rememberInfiniteTransition(label = "task").animateFloat(
        initialValue = 1f, targetValue = 0.45f,
        animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
        label = "activity",
    )
    Box(
        Modifier.size(6.dp).graphicsLayer { alpha = pulse.value }
            .background(if (bright) Color(0xFF267646) else Color(0xFF86DA9D), CircleShape)
    )
}
