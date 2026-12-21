package me.rerere.rikkahub.ui.pages.assistant.detail

import android.net.Uri
import me.rerere.rikkahub.ui.components.ui.InputDialogProperties
import me.rerere.rikkahub.ui.components.ui.inputDialogInsets
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.BackgroundCropTransform
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.components.ui.LocalAlbumPickerDialog
import me.rerere.rikkahub.ui.pages.chat.AssistantBackgroundImage
import me.rerere.rikkahub.ui.pages.chat.backgroundCropAfterGesture
import org.koin.compose.koinInject

@Composable
fun BackgroundPicker(
    modifier: Modifier = Modifier,
    background: String?,
    crop: BackgroundCropTransform = BackgroundCropTransform(),
    backgroundOpacity: Float = 1.0f,
    backgroundOpacityProvider: (() -> Float)? = null,
    labelResId: Int = R.string.assistant_page_chat_background,
    descriptionResId: Int = R.string.assistant_page_chat_background_desc,
    onUpdate: (String?, BackgroundCropTransform) -> Unit
) {
    val filesManager: FilesManager = koinInject()
    val context = LocalContext.current
    var showAppAlbum by remember { mutableStateOf(false) }
    var showPickOption by remember { mutableStateOf(false) }
    var showUrlInput by remember { mutableStateOf(false) }
    var showCropEditor by remember { mutableStateOf(false) }
    var urlInput by remember { mutableStateOf("") }
    var editorBackground by remember { mutableStateOf<String?>(null) }
    var editorInitialCrop by remember { mutableStateOf(BackgroundCropTransform()) }
    var stagedBackgroundUri by remember { mutableStateOf<Uri?>(null) }
    val previewOpacity = (backgroundOpacityProvider?.invoke() ?: backgroundOpacity).coerceIn(0f, 1f)
    val configuration = LocalConfiguration.current
    val shortScreenEdge = minOf(configuration.screenWidthDp, configuration.screenHeightDp).coerceAtLeast(1)
    val longScreenEdge = maxOf(configuration.screenWidthDp, configuration.screenHeightDp).coerceAtLeast(1)
    val screenAspectRatio = shortScreenEdge.toFloat() / longScreenEdge

    fun beginCropEditor(
        source: String,
        initialCrop: BackgroundCropTransform,
        stagedUri: Uri? = null,
    ) {
        editorBackground = source
        editorInitialCrop = initialCrop.normalized()
        stagedBackgroundUri = stagedUri
        showCropEditor = true
    }

    fun dismissCropEditor(discardStagedImage: Boolean = true) {
        if (discardStagedImage) {
            stagedBackgroundUri?.let { filesManager.deleteChatFiles(listOf(it)) }
        }
        stagedBackgroundUri = null
        editorBackground = null
        showCropEditor = false
    }

    fun stageImageForCrop(uri: Uri) {
        val localUri = filesManager.createChatFilesByContents(listOf(uri)).firstOrNull()
        if (localUri != null) {
            beginCropEditor(localUri.toString(), BackgroundCropTransform(), stagedUri = localUri)
        } else {
            Toast.makeText(context, R.string.local_album_copy_failed, Toast.LENGTH_SHORT).show()
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? -> uri?.let(::stageImageForCrop) }

    FormItem(
        modifier = modifier,
        label = {
            Text(stringResource(labelResId))
        },
        description = {
            Text(stringResource(descriptionResId))
        }
    ) {
        Button(
            onClick = {
                showPickOption = true
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = if (background != null) {
                    stringResource(R.string.assistant_page_change_background)
                } else {
                    stringResource(R.string.assistant_page_select_background)
                }
            )
        }

        if (background != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.assistant_page_background_set),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = {
                        onUpdate(null, BackgroundCropTransform())
                    }
                ) {
                    Text(stringResource(R.string.assistant_page_remove))
                }
            }

            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                BackgroundCropPreview(
                    model = background,
                    crop = crop,
                    opacity = previewOpacity,
                    modifier = Modifier
                        .widthIn(max = 160.dp)
                        .aspectRatio(screenAspectRatio),
                )
            }

            TextButton(
                onClick = {
                    beginCropEditor(background, crop)
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.assistant_page_adjust_background_crop))
            }
        }
    }

    if (showPickOption) {
        AlertDialog(
            onDismissRequest = {
                showPickOption = false
            },
            title = {
                Text(stringResource(R.string.assistant_page_select_background))
            },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            showPickOption = false
                            imagePickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.assistant_page_select_from_gallery))
                    }
                    Button(
                        onClick = {
                            showPickOption = false
                            showAppAlbum = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.image_source_app_album)) }
                    Button(
                        onClick = {
                            showPickOption = false
                            urlInput = ""
                            showUrlInput = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.assistant_page_enter_image_url))
                    }
                    if (background != null) {
                        Button(
                            onClick = {
                                showPickOption = false
                                onUpdate(null, BackgroundCropTransform())
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.assistant_page_remove_background))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showPickOption = false
                    }
                ) {
                    Text(stringResource(R.string.assistant_page_cancel))
                }
            }
        )
    }

    if (showAppAlbum) {
        LocalAlbumPickerDialog(
            onImagesSelected = { uris -> uris.firstOrNull()?.let(::stageImageForCrop) },
            onDismiss = { showAppAlbum = false },
        )
    }

    if (showUrlInput) {
        AlertDialog(
            onDismissRequest = {
                showUrlInput = false
            },
            modifier = Modifier.inputDialogInsets(),
            properties = InputDialogProperties,
            title = {
                Text(stringResource(R.string.assistant_page_enter_image_url))
            },
            text = {
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    label = { Text(stringResource(R.string.assistant_page_image_url)) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("https://example.com/image.jpg") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (urlInput.isNotBlank()) {
                            beginCropEditor(urlInput.trim(), BackgroundCropTransform())
                            showUrlInput = false
                        }
                    }
                ) {
                    Text(stringResource(R.string.assistant_page_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showUrlInput = false
                    }
                ) {
                    Text(stringResource(R.string.assistant_page_cancel))
                }
            }
        )
    }

    if (showCropEditor) {
        val source = editorBackground
        if (source != null) {
            BackgroundCropEditor(
                model = source,
                crop = editorInitialCrop,
                opacity = previewOpacity,
                onCancel = { dismissCropEditor() },
                onSave = { draft ->
                    onUpdate(source, draft.normalized())
                    dismissCropEditor(discardStagedImage = false)
                },
            )
        }
    }
}

@Composable
private fun BackgroundCropPreview(
    model: String,
    crop: BackgroundCropTransform,
    opacity: Float,
    modifier: Modifier = Modifier,
    editing: Boolean = false,
    onCancel: () -> Unit = {},
    onSave: (BackgroundCropTransform) -> Unit = {},
    clipToFrame: Boolean = true,
) {
    var sourceAspectRatio by remember(model) { mutableStateOf<Float?>(null) }
    val transientCrop = remember(model, crop) { mutableStateOf(crop.normalized()) }
    val latestOnSave = rememberUpdatedState(onSave)
    val latestSourceAspectRatio = rememberUpdatedState(sourceAspectRatio)
    val gestureModifier = if (!editing) {
        Modifier
    } else {
        // Keep the gesture coroutine alive while draft state changes; read changing values through state holders.
        Modifier.pointerInput(model) {
            awaitEachGesture {
                awaitFirstDown()
                var gestureCrop = transientCrop.value
                do {
                    val event = awaitPointerEvent()
                    val pan = event.calculatePan()
                    val zoom = event.calculateZoom()
                    if (pan.x != 0f || pan.y != 0f || zoom != 1f) {
                        val centroid = event.calculateCentroid()
                        gestureCrop = backgroundCropAfterGesture(
                            transform = gestureCrop,
                            panX = pan.x,
                            panY = pan.y,
                            zoomChange = zoom,
                            centroidX = centroid.x,
                            centroidY = centroid.y,
                            viewportWidth = size.width.toFloat(),
                            viewportHeight = size.height.toFloat(),
                            imageAspectRatio = latestSourceAspectRatio.value
                                ?: size.width.toFloat() / size.height.coerceAtLeast(1).toFloat(),
                        )
                        transientCrop.value = gestureCrop
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
            }
        }
    }
    val frameShape = RoundedCornerShape(16.dp)
    Box(
        modifier = if (clipToFrame) {
            modifier
                .clip(frameShape)
                .border(1.dp, MaterialTheme.colorScheme.outline, frameShape)
        } else modifier,
    ) {
        AssistantBackgroundImage(
            model = model,
            crop = crop,
            cropState = transientCrop,
            opacity = opacity,
            sourceAspectRatio = sourceAspectRatio,
            onSourceAspectRatio = { sourceAspectRatio = it },
            modifier = Modifier.fillMaxSize(),
        )
        if (editing) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(gestureModifier),
            )
        }
        if (editing) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        ) {
                            Text(
                                text = stringResource(R.string.assistant_page_background_crop_title),
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                        TextButton(onClick = { transientCrop.value = BackgroundCropTransform() }) {
                            Text(stringResource(R.string.assistant_page_background_crop_reset))
                        }
                    }
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                    ) {
                        Text(
                            text = stringResource(R.string.assistant_page_background_crop_desc),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onCancel) {
                        Text(stringResource(R.string.assistant_page_cancel))
                    }
                    Spacer(Modifier.size(8.dp))
                    Button(onClick = { latestOnSave.value(transientCrop.value.normalized()) }) {
                        Text(stringResource(R.string.assistant_page_background_crop_save))
                    }
                }
            }
        }
    }
}

@Composable
private fun BackgroundCropEditor(
    model: String,
    crop: BackgroundCropTransform,
    opacity: Float,
    onSave: (BackgroundCropTransform) -> Unit,
    onCancel: () -> Unit,
) {
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Box(Modifier.fillMaxSize()) {
                BackgroundCropPreview(
                    model = model,
                    crop = crop,
                    opacity = opacity,
                    modifier = Modifier.fillMaxSize(),
                    editing = true,
                    onSave = onSave,
                    onCancel = onCancel,
                    clipToFrame = false,
                )
            }
        }
    }
}
