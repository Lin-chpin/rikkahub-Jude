package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.LocalLiquidGlass

@Composable
internal fun ImessageBubble(
    isUser: Boolean,
    hasTail: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val dark = LocalDarkMode.current
    val glass = !isUser && LocalLiquidGlass.current.enabled
    val color = when {
        isUser -> if (dark) Color(0xFF004494) else Color(0xFF007AFF)
        glass -> Color.Transparent
        dark -> Color(0xFF2C2C2E)
        else -> Color(0xFFE9E9EB)
    }
    val foreground = if (isUser) Color.White else MaterialTheme.colorScheme.onSurface
    val tail = 6.dp
    MessageBubbleSurface(
        modifier = modifier
            .widthIn(max = LocalConfiguration.current.screenWidthDp.dp * 0.78f)
            .padding(start = if (!isUser && !hasTail) tail else 0.dp, end = if (isUser && !hasTail) tail else 0.dp),
        shape = imessageBubbleShape(isUser, hasTail),
        containerColor = color,
        contentColor = foreground,
        applyLiquidGlass = glass,
        onClick = onClick,
        onLongClick = onLongClick,
    ) {
        Box(Modifier.padding(
            start = 13.dp + if (!isUser && hasTail) tail else 0.dp,
            end = 13.dp + if (isUser && hasTail) tail else 0.dp,
            top = 9.dp,
            bottom = 9.dp,
        )) {
            CompositionLocalProvider(LocalContentColor provides foreground) {
                ProvideTextStyle(LocalTextStyle.current.copy(color = foreground), content = content)
            }
        }
    }
}
