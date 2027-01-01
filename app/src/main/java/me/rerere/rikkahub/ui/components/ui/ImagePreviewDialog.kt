package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import coil3.compose.AsyncImage
import coil3.compose.rememberAsyncImagePainter
import com.dokar.sonner.ToastType
import com.dokar.sonner.Toaster
import com.dokar.sonner.rememberToasterState
import com.jvziyaoyao.scale.image.pager.ImagePager
import com.jvziyaoyao.scale.zoomable.pager.rememberZoomablePagerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import org.koin.compose.koinInject

@Composable
fun ImagePreviewDialog(
    images: List<String>,
    initialPage: Int = 0,
    headerTitle: ((Int) -> String)? = null,
    onDelete: ((Int) -> Unit)? = null,
    imageKeys: List<String> = images,
    quoteActionForPage: ((Int) -> (() -> Unit)?)? = null,
    onDismissRequest: () -> Unit,
) {
    if (images.isEmpty()) {
        LaunchedEffect(Unit) { onDismissRequest() }
        return
    }

    val context = LocalContext.current
    val filesManager = koinInject<FilesManager>()
    val toaster = rememberToasterState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val keys = imageKeys.takeIf { it.size == images.size } ?: images
    val startingPage = remember { initialPage.coerceIn(images.indices) }
    val state = rememberZoomablePagerState(startingPage) { images.size }
    var selectedKey by remember { mutableStateOf(keys[startingPage]) }
    var formerIndex by remember { mutableIntStateOf(startingPage) }
    var showGrid by remember { mutableStateOf(false) }
    val page = imagePreviewFocusIndex(keys, selectedKey, formerIndex)

    // Pager indices can shift when the backing list is edited while the dialog is open.
    LaunchedEffect(keys, showGrid) {
        if (!showGrid) {
            state.scrollToPage(imagePreviewFocusIndex(keys, selectedKey, formerIndex))
            snapshotFlow { state.currentPage }.collect { index ->
                keys.getOrNull(index)?.let {
                    selectedKey = it
                    formerIndex = index
                }
            }
        }
    }

    val dismissOrReturn = { if (showGrid) showGrid = false else onDismissRequest() }
    val allLabel = stringResource(R.string.image_preview_all, images.size)
    val saving = stringResource(R.string.image_preview_saving)
    val saved = stringResource(R.string.imggen_page_image_saved_success)
    val saveFailed = stringResource(R.string.image_preview_save_failed)
    var isSaving by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = dismissOrReturn,
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        CompositionLocalProvider(LocalToaster provides toaster) {
            Toaster(
                state = toaster,
                darkTheme = LocalDarkMode.current,
                richColors = true,
                alignment = Alignment.TopCenter,
                showCloseButton = true,
            )
            Column(
                modifier = Modifier.fillMaxSize().background(Color.Black),
            ) {
                ImagePreviewHeader(
                    title = if (showGrid) {
                        allLabel
                    } else {
                        headerTitle?.invoke(page)
                            ?: stringResource(R.string.image_preview_position, page + 1, images.size)
                    },
                    showGrid = showGrid,
                    allLabel = allLabel.takeIf { images.size > 1 && !showGrid },
                    onDismiss = dismissOrReturn,
                    onShowGrid = { showGrid = true },
                )

                if (showGrid) {
                    ImagePreviewGrid(images, Modifier.weight(1f)) { index ->
                        selectedKey = keys[index]
                        formerIndex = index
                        showGrid = false
                    }
                    return@Column
                }

                ImagePager(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    pagerState = state,
                    imageLoader = { index ->
                        val painter = rememberAsyncImagePainter(images.getOrNull(index))
                        Pair(painter, painter.intrinsicSize)
                    },
                )
                if (images.size > 1) {
                    ImagePreviewStrip(images, page) { index ->
                        scope.launch { state.scrollToPage(index) }
                    }
                }
                ImagePreviewActions(
                    isSaving = isSaving,
                    onSave = {
                        if (!isSaving) {
                            val image = images[page]
                            isSaving = true
                            lifecycleOwner.lifecycleScope.launch {
                                toaster.show(saving)
                                try {
                                    filesManager.saveMessageImage(context, image)
                                    toaster.show(message = saved, type = ToastType.Success)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    toaster.show(message = saveFailed, type = ToastType.Error)
                                } finally {
                                    isSaving = false
                                }
                            }
                        }
                    },
                    onDelete = onDelete?.let { callback -> { callback(page) } },
                    onQuote = quoteActionForPage?.invoke(page),
                )
            }
        }
    }
}

@Composable
private fun ImagePreviewHeader(
    title: String,
    showGrid: Boolean,
    allLabel: String?,
    onDismiss: () -> Unit,
    onShowGrid: () -> Unit,
) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        IconButton(onClick = onDismiss, modifier = Modifier.align(Alignment.CenterStart)) {
            Icon(
                imageVector = if (showGrid) HugeIcons.ArrowLeft01 else HugeIcons.Cancel01,
                contentDescription = stringResource(if (showGrid) R.string.back else R.string.image_preview_close),
                tint = Color.White,
            )
        }
        Text(
            text = title,
            color = Color.White,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 80.dp),
        )
        if (allLabel != null) {
            TextButton(onClick = onShowGrid, modifier = Modifier.align(Alignment.CenterEnd)) {
                Text(allLabel, color = Color.White)
            }
        }
    }
}

@Composable
private fun ImagePreviewGrid(images: List<String>, modifier: Modifier, onClick: (Int) -> Unit) {
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val columns = if (maxWidth >= 600.dp) 5 else 3
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            contentPadding = PaddingValues(8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(images.size) { index ->
                ImagePreviewTile(
                    image = images[index],
                    index = index,
                    modifier = Modifier.aspectRatio(1f),
                    onClick = { onClick(index) },
                )
            }
        }
    }
}

@Composable
private fun ImagePreviewStrip(images: List<String>, page: Int, onClick: (Int) -> Unit) {
    val state = rememberLazyListState(initialFirstVisibleItemIndex = page)
    LaunchedEffect(page) {
        if (state.layoutInfo.visibleItemsInfo.none { it.index == page }) state.animateScrollToItem(page)
    }
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        state = state,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
    ) {
        items(images.size) { index ->
            ImagePreviewTile(
                image = images[index],
                index = index,
                isSelected = index == page,
                modifier = Modifier.size(52.dp),
                onClick = { onClick(index) },
            )
        }
    }
}

@Composable
private fun ImagePreviewTile(
    image: String,
    index: Int,
    modifier: Modifier,
    isSelected: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(6.dp)
    AsyncImage(
        model = image,
        contentDescription = stringResource(R.string.image_preview_image_number, index + 1),
        contentScale = ContentScale.Crop,
        modifier = modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(if (isSelected) Modifier.border(2.dp, Color.White, shape) else Modifier)
            .semantics { selected = isSelected }
            .clickable(onClick = onClick),
    )
}

@Composable
private fun ImagePreviewActions(
    isSaving: Boolean,
    onSave: () -> Unit,
    onDelete: (() -> Unit)?,
    onQuote: (() -> Unit)?,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.Center,
    ) {
        IconButton(onClick = onSave, enabled = !isSaving) {
            Icon(HugeIcons.Download01, stringResource(R.string.image_preview_save), tint = Color.White)
        }
        if (onQuote != null) {
            TextButton(onClick = onQuote) {
                Text(stringResource(R.string.image_quote_action), color = Color.White)
            }
        }
        if (onDelete != null) {
            IconButton(onClick = onDelete) {
                Icon(HugeIcons.Delete01, stringResource(R.string.delete), tint = Color.White)
            }
        }
    }
}

internal fun imagePreviewFocusIndex(keys: List<String>, selectedKey: String, formerIndex: Int): Int {
    if (keys.getOrNull(formerIndex) == selectedKey) return formerIndex
    val selectedIndex = keys.indexOf(selectedKey)
    return if (selectedIndex >= 0) selectedIndex else formerIndex.coerceIn(0, keys.lastIndex.coerceAtLeast(0))
}
