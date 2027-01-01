package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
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
import java.util.concurrent.atomic.AtomicReference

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
    val row = LocalImageQuoteRow.current
    val session = LocalImageQuoteSession.current
    val actions = if (session?.enabled == true && row?.enabled == true) {
        PhotoQuoteActions(row, session)
    } else null
    val target = row?.highlightedUrl?.let { urls.indexOf(it) }?.takeIf { it >= 0 }
    fun openPhoto(index: Int) {
        val group = actions?.row?.byUrl
        if (actions != null && group != null && urls.all(group::containsKey)) {
            actions.session.openPreview(ImagePreviewRequest(urls.map(group::getValue), group.getValue(urls[index])))
        } else {
            previewIndex = index
        }
    }
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(target) {
        if (target != null) requester.bringIntoView()
    }
    Box(Modifier.bringIntoViewRequester(requester)) {
        if (urls.size == 1) {
            ChatSinglePhoto(urls.first(), actions, target != null, onClick = { openPhoto(0) })
        } else {
            ChatLayeredPhotos(urls, actions, target, onClick = ::openPhoto)
        }
    }
    previewIndex?.let { index ->
        ImagePreviewDialog(
            images = urls,
            initialPage = index,
            quoteActionForPage = { page ->
                actions?.let { owner ->
                    owner.row.byUrl[urls[page]]?.let { quote ->
                        {
                            previewIndex = null
                            owner.session.onSelect(quote)
                        }
                    }
                }
            },
        ) { previewIndex = null }
    }
}

internal class PhotoQuoteActions(val row: ImageQuoteRow, val session: ImageQuoteSession) {
    fun quote(url: String): (() -> Unit)? = row.byUrl[url]?.let { selected ->
        { session.onSelect(selected) }
    }
}

@Composable
private fun chatPhotoAvailable(url: String): Boolean? {
    val quote = LocalImageQuoteRow.current?.byUrl?.get(url) ?: return true
    val source = rememberImageSource(quote, includeGroup = false) ?: return null
    return source.file != null
}

@Composable
private fun BoxScope.PhotoHighlight() {
    Box(Modifier.matchParentSize().border(3.dp, MaterialTheme.colorScheme.primary, photoCardShape))
}

@Composable
private fun ChatSinglePhoto(url: String, actions: PhotoQuoteActions?, highlighted: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    val cachedRatio = remember(url, context) { ChatPhotoAspectRatioCache.getOrRead(context, url) }
    var ratio by remember(url) { mutableFloatStateOf(cachedRatio ?: 1f) }
    var imageLoaded by remember(url) { mutableStateOf(false) }
    var unavailable by remember(url) { mutableStateOf(false) }
    val available = chatPhotoAvailable(url)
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
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = actions?.quote(url),
                    onLongClickLabel = stringResource(R.string.image_quote_action),
                ),
        ) {
            if (available == true) AsyncImage(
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
                    unavailable = false
                },
                onError = { unavailable = true },
            )
            if (unavailable || available == false) {
                Text(stringResource(R.string.image_quote_expired), Modifier.align(Alignment.Center))
            } else if (!imageLoaded) {
                Box(
                    Modifier.matchParentSize()
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                        .shimmer(isLoading = true),
                )
            }
            if (highlighted) PhotoHighlight()
        }
    }
}

@Composable
private fun ChatLayeredPhotos(urls: List<String>, actions: PhotoQuoteActions?, target: Int?, onClick: (Int) -> Unit) {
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
    LaunchedEffect(target) { if (target != null) activeIndex = target }
    val dragOffset = remember(urls) { Animatable(0f) }
    val dragInputOffset = remember(urls) { AtomicReference(0f) }
    // Release waits for the latest drag write; a restarted gesture commits its photo index before resetting old motion.
    val dragOffsetUpdate = remember(urls) { AtomicReference<Job?>(null) }
    var incomingStep by remember(urls) { mutableIntStateOf(-1) }
    var pendingStep by remember(urls) { mutableIntStateOf(0) }
    var releaseAnimation by remember(urls) { mutableStateOf<Job?>(null) }
    var dragStartReset by remember(urls) { mutableStateOf<Job?>(null) }
    val loadedUrls = remember(urls) { mutableStateMapOf<String, Boolean>() }
    val previewLabel = stringResource(R.string.chat_message_image_preview)
    val nextLabel = stringResource(R.string.image_preview_next)
    val previousLabel = stringResource(R.string.image_preview_previous)
    val specs = remember(urls.size) { photoLayerSpecs(urls.size) }

    fun moveTo(index: Int) {
        activeIndex = index.mod(urls.size)
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    DisposableEffect(urls) {
        onDispose {
            releaseAnimation?.cancel()
            dragStartReset?.cancel()
            dragOffsetUpdate.get()?.cancel()
        }
    }
    BoxWithConstraints(modifier = Modifier.widthIn(max = 296.dp)) {
        val sidePeek = chatPhotoStackSidePeek(urls.size)
        val verticalMargin = 12.dp
        val maxStackWidth = minOf(maxWidth, 296.dp)
        val cardWidth = chatPhotoStackCardWidth(maxStackWidth, sidePeek)
        val boundedRatio = chatPhotoStackAspectRatio(stackAspect)
        val measuredCardHeight = (cardWidth / boundedRatio).coerceIn(200.dp, 320.dp)
        val stackWidth = cardWidth + sidePeek * 2
        val stackHeight = measuredCardHeight + verticalMargin * 2
        val density = LocalDensity.current
        val cardWidthPx = with(density) { cardWidth.toPx() }
        val flickVelocity = with(density) { 800.dp.toPx() }
        val photoBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.34f)
        val photoBackground = MaterialTheme.colorScheme.surfaceVariant
        var promoteIncomingLayer by remember(urls) { mutableStateOf(false) }
        val dragState = rememberDraggableState { delta ->
            val nextDragOffset = dragInputOffset.updateAndGet { offset ->
                (offset + delta).coerceIn(-cardWidthPx, cardWidthPx)
            }
            if (nextDragOffset != 0f) {
                promoteIncomingLayer = true
                val nextIncomingStep = if (nextDragOffset < 0f) 1 else -1
                if (incomingStep != nextIncomingStep) incomingStep = nextIncomingStep
            }
            val reset = dragStartReset
            val updateJob = scope.launch(start = CoroutineStart.LAZY) {
                reset?.join()
                dragOffset.snapTo(nextDragOffset)
            }
            dragOffsetUpdate.getAndSet(updateJob)?.cancel()
            updateJob.start()
        }
        Box(
            modifier = Modifier.size(stackWidth, stackHeight),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .padding(vertical = verticalMargin)
                    .size(cardWidth, measuredCardHeight)
                    .draggable(
                        state = dragState,
                        orientation = Orientation.Horizontal,
                        onDragStarted = {
                            val interruptedStep = pendingStep
                            if (interruptedStep != 0) {
                                moveTo(chatPhotoIndexAfterPendingStep(activeIndex, interruptedStep, urls.size))
                            }
                            pendingStep = 0
                            val interruptedRelease = releaseAnimation
                            releaseAnimation = null
                            val previousReset = dragStartReset
                            val previousUpdate = dragOffsetUpdate.getAndSet(null)
                            dragInputOffset.set(0f)
                            val resetJob = scope.launch(start = CoroutineStart.LAZY) {
                                resetChatPhotoStackOffsetAfterMotion(
                                    previousReset = previousReset,
                                    interruptedRelease = interruptedRelease,
                                    previousOffsetUpdate = previousUpdate,
                                ) {
                                    dragOffset.snapTo(0f)
                                }
                            }
                            dragStartReset = resetJob
                            resetJob.start()
                        },
                        onDragStopped = { velocity ->
                            val currentOffset = dragInputOffset.get()
                            val step = chatPhotoSwipeStep(currentOffset, cardWidthPx, velocity, flickVelocity)
                            pendingStep = step
                            val previousReset = dragStartReset
                            val previousUpdate = dragOffsetUpdate.getAndSet(null)
                            val releaseJob = scope.launch(start = CoroutineStart.LAZY) {
                                val thisJob = currentCoroutineContext()[Job]
                                previousReset?.join()
                                previousUpdate?.join()
                                try {
                                    val targetOffset = if (step == 0) 0f else -step * cardWidthPx
                                    dragOffset.animateTo(
                                        targetValue = targetOffset,
                                        animationSpec = tween(
                                            durationMillis = 170,
                                            easing = FastOutSlowInEasing,
                                        ),
                                    )
                                    if (step != 0 && pendingStep == step) {
                                        moveTo(activeIndex + step)
                                        pendingStep = 0
                                    }
                                    dragInputOffset.set(0f)
                                    dragOffset.snapTo(0f)
                                } finally {
                                    if (releaseAnimation === thisJob) {
                                        pendingStep = 0
                                        dragInputOffset.set(0f)
                                        releaseAnimation = null
                                        promoteIncomingLayer = false
                                    }
                                }
                            }
                            releaseAnimation = releaseJob
                            releaseJob.start()
                        },
                    )
                    .semantics {
                        customActions = listOf(
                            CustomAccessibilityAction(previousLabel) { moveTo(activeIndex - 1); true },
                            CustomAccessibilityAction(nextLabel) { moveTo(activeIndex + 1); true },
                        )
                    }
                    .combinedClickable(
                        onClick = { onClick(activeIndex) },
                        onLongClick = actions?.quote(urls[activeIndex]),
                        onLongClickLabel = stringResource(R.string.image_quote_action),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                for (layer in specs) {
                    val imageIndex = (activeIndex + layer.relativeIndex).mod(urls.size)
                    val url = urls[imageIndex]
                    val isMain = layer.relativeIndex == 0
                    key(imageIndex, url) {
                        val loaded = loadedUrls[url] == true
                        val imageAlpha by animateFloatAsState(
                            targetValue = if (loaded) 1f else 0f,
                            animationSpec = spring(dampingRatio = 0.9f, stiffness = 420f),
                            label = "chat stacked photo fade in",
                        )
                        Box(
                            modifier = Modifier
                                .size(cardWidth, measuredCardHeight)
                                // The incoming card must pass above the other back card in either swipe direction.
                                .zIndex(
                                    when {
                                        isMain -> 2f
                                        promoteIncomingLayer && chatPhotoLayerIsIncoming(
                                            layer.relativeIndex,
                                            incomingStep,
                                            urls.size,
                                        ) -> 1f
                                        else -> 0f
                                    },
                                )
                                .graphicsLayer {
                                    val transform = chatPhotoLayerTransform(
                                        layer = layer,
                                        imageCount = urls.size,
                                        incomingStep = incomingStep,
                                        dragOffsetPx = dragOffset.value,
                                        cardWidthPx = cardWidthPx,
                                        visiblePeekPx = with(density) {
                                            layer.desiredVisiblePeekDp.dp.toPx()
                                        },
                                    )
                                    scaleX = transform.scale
                                    scaleY = transform.scale
                                    rotationZ = transform.rotationDegrees
                                    translationX = transform.translationX
                                    shadowElevation = if (
                                        promoteIncomingLayer && chatPhotoLayerIsIncoming(
                                            layer.relativeIndex,
                                            incomingStep,
                                            urls.size,
                                        )
                                    ) {
                                        maxOf(layer.elevationDp, 4f).dp.toPx()
                                    } else {
                                        layer.elevationDp.dp.toPx()
                                    }
                                    shape = photoCardShape
                                    clip = true
                                }
                                .clip(photoCardShape)
                                .background(photoBackground),
                        ) {
                            val available = chatPhotoAvailable(url)
                            if (loadedUrls[url] == false || available == false) {
                                Text(stringResource(R.string.image_quote_expired), Modifier.align(Alignment.Center))
                            } else if (!loaded) {
                                Box(
                                    Modifier.matchParentSize()
                                        .background(photoBackground.copy(alpha = 0.55f))
                                        .shimmer(isLoading = true),
                                )
                            }
                            if (available == true) AsyncImage(
                                model = chatPhotoRequest(url),
                                contentDescription = previewLabel.takeIf { isMain },
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.matchParentSize().graphicsLayer { alpha = imageAlpha },
                                onSuccess = { state ->
                                    val image = state.result.image
                                    ChatPhotoAspectRatioCache.record(url, image.width, image.height)?.let { ratio ->
                                        if (url == urls.first()) stackAspect = chatPhotoStackAspectRatio(ratio)
                                    }
                                    loadedUrls[url] = true
                                },
                                onError = { loadedUrls[url] = false },
                            )
                            Box(Modifier.matchParentSize().border(1.dp, photoBorder, photoCardShape))
                            if (isMain && target == imageIndex) PhotoHighlight()
                        }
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

internal fun chatPhotoStackSidePeek(imageCount: Int) = if (imageCount >= 4) 34.dp else 24.dp

internal fun chatPhotoStackCardWidth(maxStackWidth: Dp, sidePeek: Dp): Dp =
    (maxStackWidth - sidePeek * 2).coerceAtLeast(160.dp)

internal data class ChatPhotoLayerSpec(
    val relativeIndex: Int,
    val rotationDegrees: Float,
    val scale: Float,
    val desiredVisiblePeekDp: Float,
    val elevationDp: Float,
)

internal data class ChatPhotoLayerTransform(
    val scale: Float,
    val rotationDegrees: Float,
    val translationX: Float,
)

internal fun chatPhotoStackLayers(imageCount: Int): List<ChatPhotoLayerSpec> = photoLayerSpecs(imageCount)

internal fun chatPhotoStackLayerOffsets(imageCount: Int): List<Int> =
    photoLayerSpecs(imageCount).map { it.relativeIndex }

internal fun chatPhotoStackLayerOffsetPx(
    layer: ChatPhotoLayerSpec,
    cardWidthPx: Float,
    visiblePeekPx: Float,
): Float {
    if (layer.relativeIndex == 0) return 0f
    val side = if (layer.relativeIndex > 0) 1f else -1f
    val shrinkX = cardWidthPx * (1f - layer.scale) / 2f
    return side * (shrinkX + visiblePeekPx)
}

internal fun chatPhotoLayerIsIncoming(relativeIndex: Int, incomingStep: Int, imageCount: Int): Boolean =
    relativeIndex == incomingStep || (imageCount == 2 && relativeIndex != 0)

internal fun chatPhotoIndexAfterPendingStep(activeIndex: Int, pendingStep: Int, imageCount: Int): Int =
    if (imageCount <= 0) activeIndex else (activeIndex + pendingStep).mod(imageCount)

internal suspend fun resetChatPhotoStackOffsetAfterMotion(
    previousReset: Job?,
    interruptedRelease: Job?,
    previousOffsetUpdate: Job?,
    resetOffset: suspend () -> Unit,
) {
    previousReset?.join()
    interruptedRelease?.cancelAndJoin()
    previousOffsetUpdate?.cancelAndJoin()
    resetOffset()
}

internal fun chatPhotoLayerTransform(
    layer: ChatPhotoLayerSpec,
    imageCount: Int,
    incomingStep: Int,
    dragOffsetPx: Float,
    cardWidthPx: Float,
    visiblePeekPx: Float,
): ChatPhotoLayerTransform {
    val progress = (abs(dragOffsetPx) / cardWidthPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
    if (layer.relativeIndex == 0) {
        return ChatPhotoLayerTransform(
            scale = 1f - 0.035f * progress,
            rotationDegrees = (dragOffsetPx / cardWidthPx.coerceAtLeast(1f)) * 4f,
            translationX = dragOffsetPx,
        )
    }

    val incoming = chatPhotoLayerIsIncoming(layer.relativeIndex, incomingStep, imageCount)
    return ChatPhotoLayerTransform(
        scale = if (incoming) layer.scale + (1f - layer.scale) * progress else layer.scale,
        rotationDegrees = if (incoming) layer.rotationDegrees * (1f - progress) else layer.rotationDegrees,
        translationX = if (incoming) {
            chatPhotoStackLayerOffsetPx(layer, cardWidthPx, visiblePeekPx) * (1f - progress)
        } else {
            chatPhotoStackLayerOffsetPx(layer, cardWidthPx, visiblePeekPx)
        },
    )
}

private fun photoLayerSpecs(imageCount: Int): List<ChatPhotoLayerSpec> {
    if (imageCount <= 1) return listOf(ChatPhotoLayerSpec(0, 0f, 1f, 0f, 6f))
    val backLayers = when {
        imageCount == 2 -> listOf(ChatPhotoLayerSpec(1, 3.5f, 0.92f, 19f, 2f))
        imageCount == 3 -> listOf(
            ChatPhotoLayerSpec(-1, -3f, 0.92f, 17f, 2f),
            ChatPhotoLayerSpec(1, 3f, 0.92f, 17f, 3f),
        )
        else -> listOf(
            ChatPhotoLayerSpec(-1, -2.5f, 0.92f, 16f, 2f),
            ChatPhotoLayerSpec(2, 4.5f, 0.85f, 27f, 2.5f),
            ChatPhotoLayerSpec(1, 2.5f, 0.92f, 16f, 3f),
        )
    }
    return backLayers + ChatPhotoLayerSpec(0, 0f, 1f, 0f, 6f)
}
