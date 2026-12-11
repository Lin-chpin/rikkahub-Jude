package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal fun imessageBubbleShape(
    isUser: Boolean,
    hasTail: Boolean,
    cornerRadius: Dp = 20.dp,
    tailWidth: Dp = 6.dp,
): Shape = if (!hasTail) RoundedCornerShape(cornerRadius) else object : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val tail = with(density) { tailWidth.toPx() }.coerceIn(0f, size.width / 3f)
        val bodyRight = size.width - tail
        val radius = with(density) { cornerRadius.toPx() }.coerceAtMost(minOf(bodyRight, size.height) / 2f)
        val right = if (layoutDirection == LayoutDirection.Ltr) isUser else !isUser
        fun x(value: Float) = if (right) value else size.width - value
        // Fill, clipping and glass highlights share one closed outline, including the in-bounds tail.
        return GenericShape { _, _ ->
            moveTo(x(radius), 0f)
            lineTo(x(bodyRight - radius), 0f)
            cubicTo(x(bodyRight - radius * 0.45f), 0f, x(bodyRight), radius * 0.45f, x(bodyRight), radius)
            lineTo(x(bodyRight), size.height - radius)
            cubicTo(x(bodyRight), size.height - tail, x(bodyRight + tail * 0.35f), size.height - tail * 0.2f, x(size.width), size.height)
            cubicTo(x(bodyRight + tail * 0.1f), size.height, x(bodyRight - tail * 0.65f), size.height - tail * 0.25f, x(bodyRight - tail), size.height - tail * 0.5f)
            cubicTo(x(bodyRight - radius * 0.5f), size.height, x(bodyRight - radius * 0.7f), size.height, x(bodyRight - radius), size.height)
            lineTo(x(radius), size.height)
            cubicTo(x(radius * 0.45f), size.height, x(0f), size.height - radius * 0.45f, x(0f), size.height - radius)
            lineTo(x(0f), radius)
            cubicTo(x(0f), radius * 0.45f, x(radius * 0.45f), 0f, x(radius), 0f)
            close()
        }.createOutline(size, layoutDirection, density)
    }
}
