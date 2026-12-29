@file:OptIn(dev.chrisbanes.haze.ExperimentalHazeApi::class)

package me.rerere.rikkahub.ui.theme

import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.blurEffect
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.hazeEffect

data class LiquidGlassStyle(
    val enabled: Boolean = false,
    val blurEnabled: Boolean = false,
    val opacity: Float = 0.20f,
    val blurRadius: Float = 24f,
    val textProtection: Boolean = false,
    val workspace: Boolean = false,
) {
    // Keep stored settings stable; the blur slider now spans 0–36 dp for a visible frost range.
    val surfaceOpacity: Float get() = opacity.coerceIn(0f, 1f) * 0.50f
    val backgroundBlurRadius: Float get() = blurRadius.coerceIn(0f, 60f) * 0.6f

    internal fun protectionColor(surface: Color): Color =
        if (enabled && textProtection) surface.copy(alpha = if (workspace) 0.78f else 0.87f)
        else Color.Transparent
}
val LocalLiquidGlass = staticCompositionLocalOf { LiquidGlassStyle() }
val LocalLiquidGlassWorkspace = staticCompositionLocalOf { LiquidGlassStyle() }
val LocalLiquidGlassHaze = staticCompositionLocalOf<HazeState?> { null }

@Composable
internal fun LiquidGlassScene(
    enabled: Boolean,
    blurEnabled: Boolean,
    opacity: Float,
    blurRadius: Float,
    workspaceOpacity: Float = opacity,
    workspaceBlurRadius: Float = blurRadius,
    textProtection: Boolean = false,
    content: @Composable () -> Unit,
) {
    val glass = LiquidGlassStyle(
        enabled = enabled,
        blurEnabled = enabled && blurEnabled,
        opacity = opacity.coerceIn(0f, 1f),
        blurRadius = blurRadius.coerceIn(0f, 60f),
        textProtection = textProtection,
    )
    CompositionLocalProvider(
        LocalLiquidGlass provides glass,
        LocalLiquidGlassWorkspace provides glass.copy(
            opacity = workspaceOpacity.coerceIn(0f, 1f),
            blurRadius = workspaceBlurRadius.coerceIn(0f, 60f),
            workspace = true,
        ),
        content = content,
    )
}
/** Decoration only: no gestures, focus, padding or touch-target changes. */
@Composable
fun Modifier.liquidGlassChrome(
    shape: Shape = RectangleShape,
    hazeState: HazeState? = LocalLiquidGlassHaze.current,
): Modifier {
    val glass = LocalLiquidGlass.current
    if (!glass.enabled) return this
    val palette = glass.chromePalette(dark = LocalDarkMode.current)
    val protection = glass.protectionColor(MaterialTheme.colorScheme.surface)
    // Zero blur still needs the backdrop layer; removing it changes clear glass into a different material.
    val blur = if (glass.blurEnabled && hazeState != null) {
        Modifier.hazeEffect(hazeState) {
            clipToAreasBounds = false
            blurEffect {
                blurEnabled = true
                style = glass.backdropBlurStyle()
                blurredEdgeTreatment = BlurredEdgeTreatment(shape)
            }
        }
    } else {
        Modifier
    }
    return shadow(2.dp, shape)
        .clip(shape)
        .then(blur)
        .background(palette.tint, shape)
        .drawWithCache {
            val outline = shape.createOutline(size, layoutDirection, this)
            // Keep the bubble rim clear. The input and its toolbar share one continuous backing.
            val inset = if (glass.workspace) 0f else 4.dp.toPx()
            val backing = when {
                protection == Color.Transparent -> null
                inset == 0f -> outline
                size.minDimension <= 2 * inset -> null
                else -> shape.createOutline(
                    Size(size.width - 2 * inset, size.height - 2 * inset),
                    layoutDirection,
                    this,
                )
            }
            val glassRim = Brush.linearGradient(palette.rimColors)
            val innerBevel = Brush.linearGradient(palette.innerBevelColors)
            onDrawWithContent {
                if (backing != null) translate(inset, inset) { drawOutline(backing, protection) }
                drawContent()
                drawOutline(outline, palette.outerStroke, style = Stroke(2.dp.toPx()))
                drawOutline(outline, glassRim, style = Stroke(1.8.dp.toPx()))
                drawOutline(outline, innerBevel, style = Stroke(0.75.dp.toPx()))
            }
        }
}

internal data class LiquidGlassChromePalette(
    val tint: Color,
    val outerStroke: Color,
    val rimColors: List<Color>,
    val innerBevelColors: List<Color>,
)

internal fun LiquidGlassStyle.chromePalette(dark: Boolean): LiquidGlassChromePalette = if (dark) {
    LiquidGlassChromePalette(
        tint = Color(0xFF1C1C1E).copy(alpha = surfaceOpacity),
        outerStroke = Color.Black.copy(alpha = 0.28f),
        rimColors = listOf(
            Color.White.copy(alpha = 0.22f),
            Color(0xFF8E8E93).copy(alpha = 0.14f),
            Color.Black.copy(alpha = 0.24f),
            Color.White.copy(alpha = 0.16f),
        ),
        innerBevelColors = listOf(
            Color.White.copy(alpha = 0.12f),
            Color.Transparent,
            Color.Black.copy(alpha = 0.18f),
        ),
    )
} else {
    LiquidGlassChromePalette(
        tint = Color.White.copy(alpha = surfaceOpacity),
        outerStroke = Color(0xFF405049).copy(alpha = 0.16f),
        rimColors = listOf(
            Color(0xFFFFF8EA).copy(alpha = 0.56f),
            Color(0xFFBEC1B5).copy(alpha = 0.28f),
            Color(0xFF53645B).copy(alpha = 0.20f),
            Color(0xFFFFF8EA).copy(alpha = 0.46f),
        ),
        innerBevelColors = listOf(
            Color(0xFFFFFBF3).copy(alpha = 0.34f),
            Color.Transparent,
            Color(0xFF68766E).copy(alpha = 0.14f),
        ),
    )
}

internal fun LiquidGlassStyle.backdropBlurStyle(): HazeBlurStyle {
    return HazeBlurStyle(
        backgroundColor = Color.Transparent,
        colorEffects = emptyList(),
        blurRadius = backgroundBlurRadius.dp,
        noiseFactor = 0.015f,
        fallbackColorEffect = HazeColorEffect.tint(Color.Transparent),
    )
}
