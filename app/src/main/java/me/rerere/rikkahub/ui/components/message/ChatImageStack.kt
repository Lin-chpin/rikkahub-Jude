package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.images.ChatPhotoAspectRatioCache
import me.rerere.rikkahub.data.images.DEFAULT_CHAT_STACK_ASPECT_RATIO
import me.rerere.rikkahub.data.images.chatPhotoStackAspectRatio
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.components.ui.LocalExportContext
import me.rerere.rikkahub.ui.modifier.shimmer
import kotlin.math.abs

private val emptyImageDataUrl = Regex("^data:image/[^;]*;base64,\\s*$")
private val photoCardShape = RoundedCornerShape(22.dp)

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

    var previewIndex by remember(urls) { mutableStateOf<Int?>(null) }
    var showAllPhotos by remember(urls) { mutableStateOf(false) }
    if (urls.size == 1) {
        ChatSinglePhoto(urls.first(), onClick = { previewIndex = 0 })
    } else {
        Column(
            modifier = Modifier.widthIn(max = 260.dp).animateContentSize(),
            horizontalAlignment = Alignment.End,
        ) {
            AllPhotosButton(count = urls.size, onClick = { showAllPhotos = true })
            ChatLayeredPhotos(urls, onClick = { previewIndex = it })
        }
    }

    if (showAllPhotos) {
        ChatPhotoOverviewSheet(
            urls = urls,
            onDismiss = { showAllPhotos = false },
            onOpenPhoto = { index ->
                showAllPhotos = false
                previewIndex = index
            },
        )
    }
    previewIndex?.let { index ->
        ImagePreviewDialog(images = urls, initialPage = index) { previewIndex = null }
    }
}

@Composable
private fun AllPhotosButton(count: Int, onClick: () -> Unit) {
    val title = stringResource(R.string.chat_photo_stack_all_photos, count)
    Surface(
        onClick = onClick,
        modifier = Modifier.padding(bottom = 4.dp),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.88f),
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("⊞", fontSize = 18.sp, lineHeight = 18.sp)
            Text(title, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun ChatPhotoOverviewSheet(
    urls: List<String>,
    onDismiss: () -> Unit,
    onOpenPhoto: (Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_photo_stack_all_photos, urls.size),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            LazyVerticalGrid(
                columns = GridCells.Adaptive(96.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp, max = 520.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(urls) { index, url ->
                    AsyncImage(
                        model = chatPhotoRequest(url),
                        contentDescription = stringResource(R.string.image_preview_image_number, index + 1),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth()
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable {
                                scope.launch {
                                    sheetState.hide()
                                    onOpenPhoto(index)
                                }
                            },
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatSinglePhoto(url: String, onClick: () -> Unit) {
    val context = LocalContext.current
    val cachedRatio = remember(url, context) { ChatPhotoAspectRatioCache.getOrRead(context, url) }
    var ratio by remember(url) { mutableFloatStateOf(cachedRatio ?: 1f) }
    var imageLoaded by remember(url) { mutableStateOf(false) }
    val imageAlpha by animateFloatAsState(
        targetValue = if (imageLoaded) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.9f, stiffness = 420f),
        label = "chat photo fade in",
    )
    BoxWithConstraints(
        modifier = Modifier.widthIn(max = 240.dp)
            .animateContentSize(animationSpec = spring(dampingRatio = 0.9f, stiffness = 420f)),
    ) {
        val boundedRatio = ratio.coerceIn(0.5f, 2f)
        val widthLimit = minOf(maxWidth, 240.dp).coerceAtLeast(1.dp)
        val imageHeight = widthLimit / boundedRatio
        val height = imageHeight.coerceAtMost(320.dp)
        val width = if (imageHeight > 320.dp) height * boundedRatio else widthLimit
        Box(
            modifier = Modifier.size(width, height)
                .clip(photoCardShape)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.32f))
                .clickable(onClick = onClick),
        ) {
            AsyncImage(
                model = chatPhotoRequest(url),
                contentDescription = stringResource(R.string.chat_message_image_preview),
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize().graphicsLayer { alpha = imageAlpha },
                onSuccess = { state ->
                    val image = state.result.image
                    ChatPhotoAspectRatioCache.record(url, image.width, image.height)?.let {
                        ratio = it
                    }
                    imageLoaded = true
                },
            )
            if (!imageLoaded) {
                Box(
                    Modifier.matchParentSize()
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                        .shimmer(isLoading = true),
                )
            }
        }
    }
}

@Composable
private fun ChatLayeredPhotos(urls: List<String>, onClick: (Int) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val initialRatio = remember(urls, context) {
        ChatPhotoAspectRatioCache.getOrRead(context, urls.first())
    }
    var stackAspect by remember(urls) {
        mutableFloatStateOf(chatPhotoStackAspectRatio(initialRatio ?: DEFAULT_CHAT_STACK_ASPECT_RATIO))
    }
    var activeIndex by remember(urls) { mutableIntStateOf(0) }
    var dragOffset by remember(urls) { mutableFloatStateOf(0f) }
    var releaseAnimation by remember(urls) { mutableStateOf<Job?>(null) }
    val previewLabel = stringResource(R.string.chat_message_image_preview)
    val nextLabel = stringResource(R.string.image_preview_next)
    val previousLabel = stringResource(R.string.image_preview_previous)
    val specs = remember(urls.size) { photoLayerSpecs(urls.size) }

    fun moveTo(index: Int) {
        activeIndex = index.mod(urls.size)
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    DisposableEffect(urls) {
        onDispose { releaseAnimation?.cancel() }
    }
    BoxWithConstraints(modifier = Modifier.widthIn(max = 260.dp)) {
        val boundedRatio = chatPhotoStackAspectRatio(stackAspect)
        val maxCardWidth = minOf(maxWidth, 260.dp).coerceAtLeast(1.dp)
        val cardHeight = (maxCardWidth / boundedRatio).coerceIn(200.dp, 320.dp)
        val cardWidth = minOf(maxCardWidth, cardHeight * boundedRatio)
        val measuredCardHeight = cardWidth / boundedRatio
        val density = LocalDensity.current
        val cardWidthPx = with(density) { cardWidth.toPx() }
        val flickVelocity = with(density) { 800.dp.toPx() }
        val photoBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.34f)
        val photoBackground = MaterialTheme.colorScheme.surfaceVariant
        val dragState = rememberDraggableState { delta ->
            dragOffset = (dragOffset + delta).coerceIn(-cardWidthPx, cardWidthPx)
        }
        Box(
            modifier = Modifier.size(cardWidth, measuredCardHeight)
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
                            val from = dragOffset
                            val to = if (step == 0) 0f else -step * cardWidthPx
                            animate(
                                initialValue = from,
                                targetValue = to,
                                animationSpec = spring(dampingRatio = 0.82f, stiffness = 340f),
                            ) { value, _ -> dragOffset = value }
                            if (step != 0) {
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
            val progress = (abs(dragOffset) / cardWidthPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
            val incomingStep = if (dragOffset < 0f) 1 else -1
            for (layer in specs) {
                val imageIndex = (activeIndex + layer.relativeIndex).mod(urls.size)
                val url = urls[imageIndex]
                var loaded by remember(url) { mutableStateOf(false) }
                val imageAlpha by animateFloatAsState(
                    targetValue = if (loaded) 1f else 0f,
                    animationSpec = spring(dampingRatio = 0.9f, stiffness = 420f),
                    label = "chat stacked photo fade in",
                )
                val isMain = layer.relativeIndex == 0
                val incoming = layer.relativeIndex == incomingStep
                key(layer.relativeIndex, url) {
                    Box(
                        modifier = Modifier
                            .size(cardWidth, measuredCardHeight)
                            .graphicsLayer {
                                val targetScale = when {
                                    isMain -> 1f - 0.035f * progress
                                    incoming -> layer.scale + (1f - layer.scale) * progress
                                    else -> layer.scale
                                }
                                scaleX = targetScale
                                scaleY = targetScale
                                rotationZ = when {
                                    isMain -> (dragOffset / cardWidthPx.coerceAtLeast(1f)) * 4f
                                    incoming -> layer.rotation * (1f - progress)
                                    else -> layer.rotation
                                }
                                translationX = when {
                                    isMain -> dragOffset
                                    incoming -> layer.offsetX.dp.toPx() * (1f - progress)
                                    else -> layer.offsetX.dp.toPx()
                                }
                                translationY = if (incoming) -10.dp.toPx() * progress else 0f
                                shadowElevation = layer.elevation.dp.toPx()
                                shape = photoCardShape
                                clip = true
                            }
                            .clip(photoCardShape)
                            .background(photoBackground),
                    ) {
                        if (!loaded) {
                            Box(
                                Modifier.matchParentSize()
                                    .background(photoBackground.copy(alpha = 0.55f))
                                    .shimmer(isLoading = true),
                            )
                        }
                        AsyncImage(
                            model = chatPhotoRequest(url),
                            contentDescription = previewLabel.takeIf { isMain },
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize().graphicsLayer { alpha = imageAlpha },
                            onSuccess = { state ->
                                val image = state.result.image
                                ChatPhotoAspectRatioCache.record(url, image.width, image.height)?.let { ratio ->
                                    if (url == urls.first()) stackAspect = chatPhotoStackAspectRatio(ratio)
                                }
                                loaded = true
                            }
                        )
                        Box(Modifier.matchParentSize().border(1.dp, photoBorder, photoCardShape))
                    }
                }
            }
        }
    }
}

@Composable
private fun chatPhotoRequest(url: String): ImageRequest {
    val context = LocalContext.current
    val export = LocalExportContext.current
    return remember(url, context, export) {
        ImageRequest.Builder(context)
            .data(url)
            .allowHardware(!export)
            .build()
    }
}

internal fun chatPhotoSwipeStep(drag: Float, width: Float, velocity: Float, flickVelocity: Float): Int =
    when {
        width > 0f && abs(drag) >= width * 0.25f -> if (drag < 0f) 1 else -1
        abs(velocity) >= flickVelocity -> if (velocity < 0f) 1 else -1
        else -> 0
    }

internal fun chatPhotoStackLayerOffsets(imageCount: Int): List<Int> = photoLayerSpecs(imageCount)
    .map { it.relativeIndex }

internal fun chatPhotoStackVisibleOffsets(imageCount: Int): List<Int> = photoLayerSpecs(imageCount)
    .map { it.offsetX }

private data class PhotoLayer(
    val relativeIndex: Int,
    val rotation: Float,
    val scale: Float,
    val offsetX: Int,
    val elevation: Int,
)

private fun photoLayerSpecs(imageCount: Int): List<PhotoLayer> {
    if (imageCount <= 1) return listOf(PhotoLayer(0, 0f, 1f, 0, 5))
    val backSteps = when {
        imageCount == 2 -> listOf(1)
        imageCount == 3 -> listOf(-1, 1)
        imageCount == 4 -> listOf(-1, 1, 2)
        else -> listOf(-2, 2, -1, 1)
    }
    return backSteps.mapIndexed { index, relativeIndex ->
        val centeredBackLayer = imageCount == 4 && relativeIndex == 2
        val outwardLayer = abs(relativeIndex) - 1
        val side = if (relativeIndex > 0) 1 else -1
        PhotoLayer(
            relativeIndex = relativeIndex,
            rotation = if (centeredBackLayer) 0f else side * (3.5f + outwardLayer * 1.1f),
            scale = if (centeredBackLayer) 0.86f else 0.93f - outwardLayer * 0.035f,
            offsetX = if (centeredBackLayer) 0 else side * (22 + outwardLayer * 14),
            elevation = 2 + (backSteps.size - index),
        )
    } + PhotoLayer(relativeIndex = 0, rotation = 0f, scale = 1f, offsetX = 0, elevation = 6)
}
