package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import coil3.compose.AsyncImage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.BackgroundCropTransform
import me.rerere.rikkahub.ui.theme.LocalLiquidGlass

data class BackgroundCropTranslation(
    val x: Float,
    val y: Float,
)

/** Converts normalized pan values into viewport-relative translation after the selected zoom. */
fun backgroundCropTranslation(
    transform: BackgroundCropTransform,
    viewportWidth: Float,
    viewportHeight: Float,
    imageAspectRatio: Float = viewportAspectRatio(viewportWidth, viewportHeight),
): BackgroundCropTranslation {
    if (viewportWidth <= 0f || viewportHeight <= 0f) return BackgroundCropTranslation(0f, 0f)
    val normalized = transform.normalized()
    val maxTranslation = backgroundCropMaxTranslation(
        zoom = normalized.zoom,
        viewportWidth = viewportWidth,
        viewportHeight = viewportHeight,
        imageAspectRatio = imageAspectRatio,
    )
    return BackgroundCropTranslation(
        x = maxTranslation.x * normalized.horizontalOffset,
        y = maxTranslation.y * normalized.verticalOffset,
    )
}

fun backgroundCropAfterGesture(
    transform: BackgroundCropTransform,
    panX: Float,
    panY: Float,
    zoomChange: Float,
    centroidX: Float,
    centroidY: Float,
    viewportWidth: Float,
    viewportHeight: Float,
    imageAspectRatio: Float = viewportAspectRatio(viewportWidth, viewportHeight),
): BackgroundCropTransform {
    if (viewportWidth <= 0f || viewportHeight <= 0f) return transform.normalized()

    val current = transform.normalized()
    val nextZoom = (current.zoom * zoomChange).coerceIn(1f, 4f)
    val effectiveZoomChange = nextZoom / current.zoom
    val currentTranslation = backgroundCropTranslation(current, viewportWidth, viewportHeight, imageAspectRatio)
    val anchoredPanX = centroidX - viewportWidth / 2f
    val anchoredPanY = centroidY - viewportHeight / 2f
    val nextMax = backgroundCropMaxTranslation(nextZoom, viewportWidth, viewportHeight, imageAspectRatio)

    return BackgroundCropTransform(
        zoom = nextZoom,
        horizontalOffset = if (nextMax.x > 0f) {
            (currentTranslation.x + panX + anchoredPanX * (1f - effectiveZoomChange)) / nextMax.x
        } else {
            0f
        },
        verticalOffset = if (nextMax.y > 0f) {
            (currentTranslation.y + panY + anchoredPanY * (1f - effectiveZoomChange)) / nextMax.y
        } else {
            0f
        },
    ).normalized()
}

private fun backgroundCropMaxTranslation(
    zoom: Float,
    viewportWidth: Float,
    viewportHeight: Float,
    imageAspectRatio: Float,
): BackgroundCropTranslation {
    val aspect = imageAspectRatio.takeIf { it.isFinite() && it > 0f }
        ?: viewportAspectRatio(viewportWidth, viewportHeight)
    val baseImageWidth = maxOf(viewportWidth, viewportHeight * aspect)
    val baseImageHeight = maxOf(viewportHeight, viewportWidth / aspect)
    return BackgroundCropTranslation(
        x = ((baseImageWidth * zoom - viewportWidth) / 2f).coerceAtLeast(0f),
        y = ((baseImageHeight * zoom - viewportHeight) / 2f).coerceAtLeast(0f),
    )
}

private fun viewportAspectRatio(width: Float, height: Float): Float =
    if (width > 0f && height > 0f) width / height else 1f

fun Modifier.backgroundCrop(transform: BackgroundCropTransform): Modifier = graphicsLayer {
    val normalized = transform.normalized()
    val translation = backgroundCropTranslation(normalized, size.width, size.height)
    scaleX = normalized.zoom
    scaleY = normalized.zoom
    translationX = translation.x
    translationY = translation.y
}

fun Assistant.backgroundCropFor(useVoiceCallBackground: Boolean): BackgroundCropTransform =
    if (useVoiceCallBackground) voiceCallBackgroundCrop else backgroundCrop

@Composable
fun AssistantBackgroundImage(
    model: String,
    modifier: Modifier = Modifier,
    crop: BackgroundCropTransform = BackgroundCropTransform(),
    cropState: State<BackgroundCropTransform>? = null,
    opacity: Float = 1f,
    sourceAspectRatio: Float? = null,
    onSourceAspectRatio: ((Float) -> Unit)? = null,
) {
    var loadedAspectRatio by remember(model) { mutableStateOf<Float?>(null) }
    val imageAspectRatio = sourceAspectRatio ?: loadedAspectRatio

    BoxWithConstraints(
        modifier = modifier.clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        val density = LocalDensity.current
        val viewportWidthPx = with(density) { maxWidth.toPx() }
        val viewportHeightPx = with(density) { maxHeight.toPx() }
        val frameAspectRatio = viewportAspectRatio(viewportWidthPx, viewportHeightPx)
        val aspect = imageAspectRatio?.takeIf { it.isFinite() && it > 0f } ?: frameAspectRatio
        val baseImageWidth = if (aspect > frameAspectRatio) maxHeight * aspect else maxWidth
        val baseImageHeight = if (aspect > frameAspectRatio) maxHeight else maxWidth / aspect
        val normalizedCrop = crop.normalized()

        AsyncImage(
            model = model,
            contentDescription = null,
            contentScale = ContentScale.FillBounds,
            onSuccess = { state ->
                val image = state.result.image
                if (image.width > 0 && image.height > 0) {
                    val loadedAspect = image.width.toFloat() / image.height.toFloat()
                    if (sourceAspectRatio == null && loadedAspectRatio != loadedAspect) {
                        loadedAspectRatio = loadedAspect
                    }
                    if (onSourceAspectRatio != null) onSourceAspectRatio(loadedAspect)
                }
            },
            modifier = Modifier
                .requiredSize(baseImageWidth, baseImageHeight)
                .graphicsLayer {
                    // Read the live draft in the draw layer so each gesture frame avoids layout work.
                    val currentCrop = (cropState?.value ?: normalizedCrop).normalized()
                    val translation = backgroundCropTranslation(
                        transform = currentCrop,
                        viewportWidth = viewportWidthPx,
                        viewportHeight = viewportHeightPx,
                        imageAspectRatio = aspect,
                    )
                    scaleX = currentCrop.zoom
                    scaleY = currentCrop.zoom
                    translationX = translation.x
                    translationY = translation.y
                    alpha = opacity.coerceIn(0f, 1f)
                },
        )
    }
}

@Composable
fun AssistantBackground(
    setting: Settings,
    modifier: Modifier,
    assistant: Assistant? = null,
    useVoiceCallBackground: Boolean = false,
) {
    val targetAssistant = assistant ?: setting.getCurrentAssistant()
    val background = if (useVoiceCallBackground) {
        targetAssistant.voiceCallBackground
    } else {
        targetAssistant.background
    }
    val backgroundOpacity = if (useVoiceCallBackground) {
        targetAssistant.voiceCallBackgroundOpacity
    } else {
        targetAssistant.backgroundOpacity
    }
    val backgroundCrop = targetAssistant.backgroundCropFor(useVoiceCallBackground)
    val glassBackdrop = LocalLiquidGlass.current.enabled && !useVoiceCallBackground
    if (background != null || glassBackdrop) {
        val backgroundColor = MaterialTheme.colorScheme.background
        val previewOpacity = backgroundOpacity.coerceIn(0f, 1f)
        Box(
            modifier = if (glassBackdrop) {
                modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).clipToBounds()
            } else modifier,
        ) {
            if (background != null) {
                AssistantBackgroundImage(
                    model = background,
                    crop = backgroundCrop,
                    opacity = previewOpacity,
                    modifier = Modifier.fillMaxSize(),
                )

                // 全屏渐变遮罩
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    backgroundColor.copy(alpha = 0.2f),
                                    backgroundColor.copy(alpha = 0.5f)
                                )
                            )
                        )
                )
            }
        }
    }
}
