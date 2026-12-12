package me.rerere.rikkahub.ui.pages.setting

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.ai.unsupportedImageReferenceModelName
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.components.ui.ImageSourcePickerDialog
import me.rerere.rikkahub.ui.components.ui.LocalAlbumPickerDialog
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

@Composable
internal fun SettingImageReferencePage(vm: SettingImageReferenceVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val canEdit = !settings.init && !busy
    val config = settings.imageReferenceConfig
    val unsupportedImageModelName = unsupportedImageReferenceModelName(settings)
    val assistants = settings.assistants.associateBy { it.id.toString() }
    val boundIds = config.assistantRefs.mapTo(mutableSetOf()) { it.assistantId }

    var showImageSource by rememberSaveable { mutableStateOf(false) }
    var showAppAlbum by rememberSaveable { mutableStateOf(false) }
    var selectingAssistant by rememberSaveable { mutableStateOf(false) }
    var pickerAssistantId by rememberSaveable { mutableStateOf<String?>(null) }
    var replacing by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { vm.save(it, pickerAssistantId, replacing) }
    }
    fun pick(id: String?, replace: Boolean = false) {
        pickerAssistantId = id
        replacing = replace
        showImageSource = true
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.image_reference_title)) },
                navigationIcon = { BackButton() },
            )
        },
    ) { padding ->
        LazyColumn(
            contentPadding = padding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.image_reference_enable)) },
                        trailingContent = {
                            Switch(
                                checked = config.enabled,
                                onCheckedChange = vm::setEnabled,
                                enabled = canEdit,
                            )
                        },
                    )
                }
                Text(
                    text = stringResource(R.string.image_reference_isolation),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                unsupportedImageModelName?.let { modelName ->
                    Text(
                        text = stringResource(R.string.image_reference_unsupported_model_warning, modelName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
            item {
                Text(stringResource(R.string.image_reference_user), style = MaterialTheme.typography.titleMedium)
                val path = config.userImagePath
                if (path == null) {
                    OutlinedButton(
                        onClick = { pick(null) },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        enabled = canEdit,
                    ) { Text(stringResource(R.string.image_reference_add_user)) }
                } else {
                    ReferenceSlot(
                        path = path,
                        resolvePreview = vm::previewPath,
                        enabled = config.userEnabled,
                        canEdit = canEdit,
                        onToggle = { vm.setSlotEnabled(null, it) },
                        onReplace = { pick(null, replace = true) },
                        onDelete = { vm.delete(null) },
                    )
                }
            }
            item {
                Text(stringResource(R.string.image_reference_assistants), style = MaterialTheme.typography.titleMedium)
                OutlinedButton(
                    onClick = { selectingAssistant = true },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    enabled = canEdit && assistants.isNotEmpty(),
                ) { Text(stringResource(R.string.image_reference_add_assistant)) }
            }
            items(config.assistantRefs.filter { it.assistantId in assistants }, key = { it.assistantId }) { ref ->
                ReferenceSlot(
                    path = ref.imagePath,
                    resolvePreview = vm::previewPath,
                    enabled = ref.enabled,
                    canEdit = canEdit,
                    assistant = assistants[ref.assistantId],
                    onToggle = { vm.setSlotEnabled(ref.assistantId, it) },
                    onReplace = { pick(ref.assistantId, replace = true) },
                    onDelete = { vm.delete(ref.assistantId) },
                )
            }
        }
    }

    if (showImageSource) {
        ImageSourcePickerDialog(
            onPhoneGallery = {
                showImageSource = false
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            onAppAlbum = { showImageSource = false; showAppAlbum = true },
            onDismiss = { showImageSource = false },
        )
    }
    if (showAppAlbum) {
        LocalAlbumPickerDialog(
            onImagesSelected = { uris -> uris.firstOrNull()?.let { vm.save(it, pickerAssistantId, replacing) } },
            onDismiss = { showAppAlbum = false },
        )
    }

    if (selectingAssistant) {
        AlertDialog(
            onDismissRequest = { selectingAssistant = false },
            title = { Text(stringResource(R.string.image_reference_choose_assistant)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(settings.assistants, key = { it.id.toString() }) { assistant ->
                        val id = assistant.id.toString()
                        val name = assistantDisplayName(assistant)
                        ListItem(
                            headlineContent = { Text(name) },
                            leadingContent = { UIAvatar(name, assistant.avatar, Modifier.size(36.dp)) },
                            trailingContent = if (id in boundIds) {
                                { Text(stringResource(R.string.image_reference_bound)) }
                            } else null,
                            modifier = Modifier.clickable {
                                selectingAssistant = false
                                if (id in boundIds) vm.showAlreadyBound() else pick(id)
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selectingAssistant = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
    error?.let { message ->
        AlertDialog(
            onDismissRequest = vm::dismissError,
            text = { Text(stringResource(message)) },
            confirmButton = {
                TextButton(onClick = vm::dismissError) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }
}

@Composable
private fun assistantDisplayName(assistant: Assistant): String =
    assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }

@Composable
private fun ReferenceSlot(
    path: String,
    resolvePreview: suspend (String) -> String?,
    enabled: Boolean,
    canEdit: Boolean,
    onToggle: (Boolean) -> Unit,
    onReplace: () -> Unit,
    onDelete: () -> Unit,
    assistant: Assistant? = null,
) {
    val preview by produceState<String?>(null, path) {
        value = resolvePreview(path)?.let { File(it).toUri().toString() }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (assistant != null) {
                val name = assistantDisplayName(assistant)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    UIAvatar(name, assistant.avatar, Modifier.size(32.dp))
                    Text(name, style = MaterialTheme.typography.titleSmall)
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                preview?.let { uri ->
                    ZoomableAsyncImage(
                        model = uri,
                        contentDescription = stringResource(R.string.image_reference_title),
                        modifier = Modifier.size(64.dp).clip(MaterialTheme.shapes.medium),
                        contentScale = ContentScale.Crop,
                    )
                }
                Text(
                    stringResource(R.string.image_reference_slot_enable),
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = enabled, onCheckedChange = onToggle, enabled = canEdit)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onReplace, enabled = canEdit) {
                    Text(stringResource(R.string.image_reference_replace))
                }
                TextButton(onClick = onDelete, enabled = canEdit) {
                    Text(stringResource(R.string.image_reference_delete))
                }
            }
        }
    }
}
