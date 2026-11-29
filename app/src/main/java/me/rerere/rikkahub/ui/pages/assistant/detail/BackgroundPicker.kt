package me.rerere.rikkahub.ui.pages.assistant.detail

import android.net.Uri
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.BackgroundCropTransform
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.pages.chat.backgroundCropAfterGesture
import me.rerere.rikkahub.ui.pages.chat.AssistantBackgroundImage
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
    var showPickOption by remember { mutableStateOf(false) }
    var showUrlInput by remember { mutableStateOf(false) }
    var showCropEditor by remember { mutableStateOf(false) }
    var urlInput by remember { mutableStateOf("") }
    var cropDraft by remember(crop, background) { mutableStateOf(crop.normalized()) }
    val previewOpacity = (backgroundOpacityProvider?.invoke() ?: backgroundOpacity).coerceIn(0f, 1f)

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        uri?.let {
            val localUris = filesManager.createChatFilesByContents(listOf(it))
            localUris.firstOrNull()?.let { localUri ->
                onUpdate(localUri.toString(), BackgroundCropTransform())
            }
        }
    }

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

            BackgroundCropPreview(
                model = background,
                crop = crop,
                opacity = previewOpacity,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp),
            )

            TextButton(
                onClick = {
                    cropDraft = crop.normalized()
                    showCropEditor = true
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

    if (showUrlInput) {
        AlertDialog(
            onDismissRequest = {
                showUrlInput = false
            },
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
                            onUpdate(urlInput.trim(), BackgroundCropTransform())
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

    if (showCropEditor && background != null) {
        AlertDialog(
            onDismissRequest = {
                showCropEditor = false
            },
            title = {
                Text(stringResource(R.string.assistant_page_background_crop_title))
            },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.assistant_page_background_crop_desc),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    BackgroundCropPreview(
                        model = background,
                        crop = cropDraft,
                        opacity = previewOpacity,
                        onCropChange = { cropDraft = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onUpdate(background, cropDraft.normalized())
                        showCropEditor = false
                    }
                ) {
                    Text(stringResource(R.string.assistant_page_confirm))
                }
            },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = {
                            cropDraft = BackgroundCropTransform()
                        }
                    ) {
                        Text(stringResource(R.string.assistant_page_background_crop_reset))
                    }
                    TextButton(
                        onClick = {
                            showCropEditor = false
                        }
                    ) {
                        Text(stringResource(R.string.assistant_page_cancel))
                    }
                }
            }
        )
    }
}

@Composable
private fun BackgroundCropPreview(
    model: String,
    crop: BackgroundCropTransform,
    opacity: Float,
    onCropChange: ((BackgroundCropTransform) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val configuration = LocalConfiguration.current
    val viewportAspectRatio = configuration.screenWidthDp.coerceAtLeast(1).toFloat() /
        configuration.screenHeightDp.coerceAtLeast(1).toFloat()
    var sourceAspectRatio by remember(model) { mutableStateOf<Float?>(null) }

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val previewHeight = minOf(maxHeight, maxWidth / viewportAspectRatio)
        val previewWidth = previewHeight * viewportAspectRatio
        val frameShape = RoundedCornerShape(16.dp)
        val gestureModifier = onCropChange?.let { onChange ->
            Modifier.pointerInput(crop, onChange, sourceAspectRatio) {
                detectTransformGestures { centroid, pan, zoomChange, _ ->
                    onChange(
                        backgroundCropAfterGesture(
                            transform = crop,
                            panX = pan.x,
                            panY = pan.y,
                            zoomChange = zoomChange,
                            centroidX = centroid.x,
                            centroidY = centroid.y,
                            viewportWidth = size.width.toFloat(),
                            viewportHeight = size.height.toFloat(),
                            imageAspectRatio = sourceAspectRatio ?: viewportAspectRatio,
                        ),
                    )
                }
            }
        } ?: Modifier
        AssistantBackgroundImage(
            model = model,
            crop = crop,
            opacity = opacity,
            sourceAspectRatio = sourceAspectRatio,
            onSourceAspectRatio = { sourceAspectRatio = it },
            modifier = Modifier
                .size(previewWidth, previewHeight)
                .clip(frameShape)
                .border(1.dp, MaterialTheme.colorScheme.outline, frameShape)
                .then(gestureModifier)
                .fillMaxSize(),
        )
    }
}
