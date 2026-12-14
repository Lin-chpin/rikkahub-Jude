package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Surface
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.liquidGlassChrome

internal val ChatMessageBubbleShape: Shape = RoundedCornerShape(16.dp)

@Composable
internal fun MessageBubbleSurface(
    modifier: Modifier = Modifier,
    shape: Shape = ChatMessageBubbleShape,
    containerColor: Color,
    contentColor: Color = contentColorFor(containerColor),
    applyLiquidGlass: Boolean = false,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    if (applyLiquidGlass) {
        val glassModifier = modifier
            .liquidGlassChrome(shape)
            .clip(shape)
        Box(
            modifier = glassModifier.bubbleClicks(onClick, onLongClick),
        ) {
            CompositionLocalProvider(LocalContentColor provides contentColor, content = content)
        }
    } else {
        Surface(
            modifier = modifier.bubbleClicks(onClick, onLongClick),
            shape = shape,
            color = containerColor,
            contentColor = contentColor,
            content = content,
        )
    }
}

internal fun Modifier.bubbleClicks(onClick: (() -> Unit)?, onLongClick: (() -> Unit)?): Modifier =
    when {
        onLongClick != null -> combinedClickable(
            onClick = onClick ?: {},
            onLongClick = onLongClick,
            hapticFeedbackEnabled = true,
        )
        onClick != null -> clickable(onClick = onClick)
        else -> this
    }
