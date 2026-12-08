package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.placeholder
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.components.ui.LocalExportContext
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import kotlin.math.abs

private val emptyImageDataUrl = Regex("^data:image/[^;]*;base64,\\s*$")

@Composable
internal fun ChatImageStack(images: List<UIMessagePart.Image>) {
    val urls = remember(images) {
        images.map { it.url }.filterNot { it.isBlank() || emptyImageDataUrl.matches(it) }
    }
    if (urls.isEmpty()) {
        Box(
            Modifier.size(72.dp)
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .shimmer(isLoading = true),
        )
        return
    }

    var previewIndex by remember { mutableStateOf<Int?>(null) }
    if (urls.size == 1) {
        ChatSinglePhoto(urls.first(), onClick = { previewIndex = 0 })
    } else {
        ChatLayeredPhotos(urls, onClick = { previewIndex = it })
    }
    previewIndex?.let { index ->
        ImagePreviewDialog(images = urls, initialPage = index) { previewIndex = null }
    }
}

@Composable
private fun ChatSinglePhoto(url: String, onClick: () -> Unit) {
    var ratio by remember(url) { mutableFloatStateOf(1f) }
    BoxWithConstraints(modifier = Modifier.widthIn(max = 240.dp)) {
        val width = minOf(maxWidth, 240.dp * ratio).coerceAtLeast(1.dp)
        val height = (width / ratio).coerceIn(1.dp, 240.dp)
        AsyncImage(
            model = chatPhotoRequest(url),
            contentDescription = stringResource(R.string.chat_message_image_preview),
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(width, height)
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable(onClick = onClick),
            onSuccess = { state ->
                val image = state.result.image
                if (image.width > 0 && image.height > 0) ratio = image.width.toFloat() / image.height
            },
        )
    }
}

@Composable
private fun ChatLayeredPhotos(urls: List<String>, onClick: (Int) -> Unit) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    var activeImage by remember { mutableStateOf(urls.first()) }
    val activeIndex = urls.indexOf(activeImage).coerceAtLeast(0)
    var dragOffset by remember(urls) { mutableFloatStateOf(0f) }
    var releaseAnimation by remember { mutableStateOf<Job?>(null) }
    val stackDirection by remember(urls) { derivedStateOf { if (dragOffset > 0f) -1 else 1 } }
    val previewLabel = stringResource(R.string.chat_message_image_preview)
    val nextLabel = stringResource(R.string.image_preview_next)
    val previousLabel = stringResource(R.string.image_preview_previous)

    fun moveTo(index: Int) {
        activeImage = urls[index.mod(urls.size)]
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    DisposableEffect(urls) {
        onDispose { releaseAnimation?.cancel() }
    }
    BoxWithConstraints(modifier = Modifier.widthIn(max = 240.dp)) {
        val cardWidth = (maxWidth - 24.dp).coerceAtLeast(1.dp)
        val density = LocalDensity.current
        val cardWidthPx = with(density) { cardWidth.toPx() }
        val flickVelocity = with(density) { 800.dp.toPx() }
        val shape = MaterialTheme.shapes.medium
        val photoBackground = MaterialTheme.colorScheme.surfaceVariant
        val dragState = rememberDraggableState { delta ->
            dragOffset = (dragOffset + delta).coerceIn(-cardWidthPx, cardWidthPx)
        }
        Box(
            modifier = Modifier
                .size(maxWidth, cardWidth * 0.78f + 12.dp)
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    onDragStarted = {
                        releaseAnimation?.cancel()
                        dragOffset = 0f
                    },
                    onDragStopped = { velocity ->
                        val step = chatPhotoSwipeStep(dragOffset, cardWidthPx, velocity, flickVelocity)
                        releaseAnimation = scope.launch {
                            if (step == 0) {
                                animate(dragOffset, 0f, animationSpec = spring()) { value, _ -> dragOffset = value }
                            } else {
                                animate(dragOffset, -(step * cardWidthPx), animationSpec = tween(150)) { value, _ ->
                                    dragOffset = value
                                }
                                moveTo(activeIndex + step)
                                dragOffset = 0f
                            }
                        }
                    },
                )
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction(previousLabel) { moveTo(activeIndex - 1); true },
                        CustomAccessibilityAction(nextLabel) { moveTo(activeIndex + 1); true },
                    )
                }
                .clickable(onClick = { onClick(activeIndex) }),
            contentAlignment = Alignment.Center,
        ) {
            val layerCount = minOf(urls.size, photoLayers.size)
            for (depth in layerCount - 1 downTo 0) {
                val index = (activeIndex + depth * stackDirection).mod(urls.size)
                val layer = photoLayers[depth]
                key(urls[index]) {
                    AsyncImage(
                        model = chatPhotoRequest(urls[index]),
                        contentDescription = previewLabel.takeIf { depth == 0 },
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(cardWidth, cardWidth * 0.78f)
                            .graphicsLayer {
                                val fraction = (abs(dragOffset) / cardWidthPx).coerceIn(0f, 1f)
                                val next = photoLayers[(depth - 1).coerceAtLeast(0)]
                                val scale = layer.scale + (next.scale - layer.scale) * fraction
                                scaleX = scale
                                scaleY = scale
                                rotationZ = if (depth == 0) {
                                    (dragOffset / cardWidthPx) * 8f
                                } else {
                                    layer.rotation + (next.rotation - layer.rotation) * fraction
                                }
                                translationX = if (depth == 0) dragOffset else {
                                    (layer.offsetX + (next.offsetX - layer.offsetX) * fraction).dp.toPx()
                                }
                                shadowElevation = 2.dp.toPx()
                                this.shape = shape
                                clip = true
                            }
                            .background(photoBackground),
                    )
                }
            }
            Text(
                text = stringResource(R.string.image_preview_position, activeIndex + 1, urls.size),
                color = MaterialTheme.colorScheme.inverseOnSurface,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.TopEnd)
                    .padding(end = 16.dp, top = 10.dp)
                    .graphicsLayer { translationX = dragOffset }
                    .background(MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.72f), CircleShape)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun chatPhotoRequest(url: String): ImageRequest {
    val context = LocalContext.current
    val export = LocalExportContext.current
    val placeholder = if (LocalDarkMode.current) R.drawable.placeholder_dark else R.drawable.placeholder
    return remember(url, context, export, placeholder) {
        ImageRequest.Builder(context)
            .data(url)
            .placeholder(placeholder)
            .allowHardware(!export)
            .build()
    }
}

internal fun chatPhotoSwipeStep(drag: Float, width: Float, velocity: Float, flickVelocity: Float): Int =
    when {
        abs(drag) >= width * 0.25f -> if (drag < 0f) 1 else -1
        abs(velocity) >= flickVelocity -> if (velocity < 0f) 1 else -1
        else -> 0
    }

private data class PhotoLayer(val rotation: Float, val scale: Float, val offsetX: Int)

private val photoLayers = listOf(
    PhotoLayer(rotation = 0f, scale = 1f, offsetX = 0),
    PhotoLayer(rotation = 3.5f, scale = 0.94f, offsetX = 10),
    PhotoLayer(rotation = -3.5f, scale = 0.88f, offsetX = -8),
)
