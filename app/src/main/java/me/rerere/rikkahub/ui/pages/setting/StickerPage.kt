package me.rerere.rikkahub.ui.pages.setting

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.AppScope
import okhttp3.OkHttpClient
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.readStickerFile
import me.rerere.rikkahub.data.files.validStickerUrl
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.StickerDiskCache
import me.rerere.rikkahub.ui.components.ui.loadSticker
import me.rerere.rikkahub.ui.components.ui.awaitStickerDownload
import me.rerere.rikkahub.ui.components.ui.stickerHttpClient
import me.rerere.rikkahub.ui.components.ui.StickerImage
import me.rerere.rikkahub.ui.components.ui.StickerPreview
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StickerAssistants(assistants: List<Assistant>, enabled: Boolean, onToggle: (Uuid) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val unnamed = stringResource(R.string.extension_content_unnamed)
    val selected = assistants.filter { it.enableStickers }
    val summary = when (selected.size) {
        0 -> stringResource(R.string.stickers_none)
        assistants.size -> stringResource(R.string.stickers_all_assistants)
        else -> stringResource(
            R.string.stickers_selected_assistants, selected.size,
            selected.joinToString("、", limit = 3, truncated = "…") { it.name.ifBlank { unnamed } },
        )
    }
    ExposedDropdownMenuBox(
        expanded = expanded && enabled,
        onExpandedChange = { if (enabled) expanded = it },
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = summary,
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            enabled = enabled,
            label = { Text(stringResource(R.string.stickers_chat)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded && enabled) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            assistants.forEach { assistant ->
                DropdownMenuItem(
                    text = {
                        Text(assistant.name.ifBlank { unnamed }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    leadingIcon = { Checkbox(checked = assistant.enableStickers, onCheckedChange = null) },
                    onClick = { onToggle(assistant.id) },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )
            }
        }
    }
}

@Composable
internal fun StickerPage(vm: SettingVM = koinViewModel(), store: SettingsStore = koinInject()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val appScope = koinInject<AppScope>()
    val conversations = koinInject<ConversationRepository>()
    val baseClient = koinInject<OkHttpClient>()
    val client = remember(baseClient) { stickerHttpClient(baseClient) }
    val disk = remember(context) { StickerDiskCache(context.filesDir, context.cacheDir) }
    var busy by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Sticker?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }

    var managing by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf(emptySet<String>()) }
    var deleteIds by remember { mutableStateOf(emptySet<String>()) }
    val reloads = remember { mutableStateMapOf<String, Int>() }
    val allIds = remember(settings.stickers) { settings.stickers.mapTo(mutableSetOf(), Sticker::id) }
    val checkedIds = remember(selection, allIds) { selection.intersect(allIds) }

    fun finishSelection() {
        managing = false
        selection = emptySet()
        deleteIds = emptySet()
    }
    BackHandler(enabled = managing) { if (!busy) finishSelection() }

    fun execute(operation: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                operation()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(context, R.string.stickers_failure, Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }
    suspend fun cleanupSticker(url: String) {
        try {
            awaitStickerDownload(url)
            store.deleteStickerCacheIfUnlisted(url) {
                conversations.deleteStickerCacheIfUnused(url) { disk.delete(url) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the cache when references cannot be verified.
        }
    }

    suspend fun updateStickers(transform: (List<Sticker>) -> List<Sticker>) {
        var discarded = emptySet<String>()
        store.update { latest ->
            val updated = transform(latest.stickers)
            discarded = latest.stickers.map(Sticker::url).toSet() - updated.map(Sticker::url).toSet()
            latest.copy(stickers = updated)
        }
        if (discarded.isNotEmpty()) appScope.launch(Dispatchers.IO) {
            discarded.forEach { url ->
                launch { cleanupSticker(url) }
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) execute {
            val batch = withContext(Dispatchers.IO) { readStickerFile(context, uri) }
            val added = store.insertStickers(batch)
            val count = added.size
            if (added.isNotEmpty()) appScope.launch(Dispatchers.IO) {
                supervisorScope {
                    added.forEach { sticker ->
                        launch {
                            try {
                                if (store.settingsFlowRaw.first().stickers.any { it.url == sticker.url }) {
                                    loadSticker(disk, sticker.url, client)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // A failed prefetch can be retried when the sticker is opened.
                            }
                            cleanupSticker(sticker.url)
                        }
                    }
                }
            }
            val report = context.getString(R.string.stickers_report, count, batch.items.size - count, batch.invalid)
            Toast.makeText(context, report, Toast.LENGTH_LONG).show()
        }
    }

    fun applyBatch(action: StickerBatchAction, ids: Set<String>) {
        execute {
            updateStickers { it.applyStickerBatch(ids, action) }
            finishSelection()
        }
    }

    Scaffold(topBar = {
        TopAppBar(
            title = {
                Text(if (managing) stringResource(R.string.stickers_selected, checkedIds.size)
                    else stringResource(R.string.stickers_title))
            },
            navigationIcon = { if (!managing) BackButton() },
            actions = {
                TextButton(
                    enabled = !busy && (managing || allIds.isNotEmpty()),
                    onClick = { if (managing) finishSelection() else managing = true },
                ) { Text(stringResource(if (managing) R.string.cancel else R.string.stickers_manage)) }
            },
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
            if (managing) {
                val allSelected = checkedIds.isNotEmpty() && checkedIds.size == allIds.size
                val actionable = !busy && checkedIds.isNotEmpty()
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    TextButton(
                        enabled = !busy && allIds.isNotEmpty(),
                        onClick = { selection = if (allSelected) emptySet() else allIds },
                    ) { Text(stringResource(if (allSelected) R.string.stickers_clear else R.string.stickers_select_all)) }
                    TextButton(enabled = actionable, onClick = { applyBatch(StickerBatchAction.Enable, checkedIds) }) {
                        Text(stringResource(R.string.stickers_enable))
                    }
                    TextButton(enabled = actionable, onClick = { applyBatch(StickerBatchAction.Disable, checkedIds) }) {
                        Text(stringResource(R.string.stickers_disable))
                    }
                    TextButton(enabled = actionable, onClick = {
                        checkedIds.forEach { reloads[it] = (reloads[it] ?: 0) + 1 }
                        finishSelection()
                    }) { Text(stringResource(R.string.stickers_reload)) }
                    TextButton(
                        enabled = actionable,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = { deleteIds = checkedIds },
                    ) { Text(stringResource(R.string.delete)) }
                }
            } else {
                StickerAssistants(settings.assistants, enabled = !settings.init && !busy) { id ->
                    vm.updateSettings { it.copy(assistants = it.assistants.toggleStickerAccess(id)) }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(modifier = Modifier.weight(1f), enabled = !busy && !settings.init, onClick = {
                        adding = true
                        selected = Sticker(url = "", description = "")
                    }) { Text(stringResource(R.string.stickers_add)) }
                    OutlinedButton(modifier = Modifier.weight(1f), enabled = !busy && !settings.init, onClick = {
                        picker.launch(arrayOf("*/*"))
                    }) { Text(stringResource(R.string.stickers_import)) }
                }
                Text(
                    stringResource(R.string.stickers_hint), Modifier.padding(vertical = 12.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(settings.stickers, key = Sticker::id) { sticker ->
                    val checked = sticker.id in checkedIds
                    Card(onClick = {
                        if (managing) {
                            selection = if (checked) checkedIds - sticker.id else checkedIds + sticker.id
                        } else {
                            adding = false
                            selected = sticker
                        }
                    }, enabled = !busy) {
                        Box {
                            StickerImage(
                                url = sticker.url,
                                description = sticker.description,
                                modifier = Modifier.fillMaxWidth().aspectRatio(1f).alpha(if (sticker.enabled) 1f else .4f),
                                contentScale = ContentScale.Crop,
                                retry = reloads[sticker.id] ?: 0,
                            )
                            if (managing) {
                                Surface(
                                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                                    shape = MaterialTheme.shapes.small,
                                ) {
                                    Checkbox(checked = checked, onCheckedChange = null, modifier = Modifier.padding(2.dp))
                                }
                            }
                        }
                        Text(sticker.description, Modifier.padding(6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    if (deleteIds.isNotEmpty()) AlertDialog(
        onDismissRequest = { deleteIds = emptySet() },
        title = { Text(stringResource(R.string.stickers_delete_many, deleteIds.size)) },
        confirmButton = {
            TextButton(onClick = {
                applyBatch(StickerBatchAction.Delete, deleteIds)
                deleteIds = emptySet()
            }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = { deleteIds = emptySet() }) { Text(stringResource(R.string.cancel)) }
        },
    )
    selected?.let { item ->
        StickerEditor(item, adding, busy, onClose = { selected = null }, onDelete = { deleting = true }) { updated ->
            execute {
                var saved = false
                updateStickers { latest ->
                    val list = latest.saveSticker(updated, adding)
                    saved = list != null
                    list ?: latest
                }
                if (saved) selected = null
                else Toast.makeText(context, R.string.stickers_conflict, Toast.LENGTH_LONG).show()
            }
        }
        if (deleting) AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text(stringResource(R.string.stickers_delete)) },
            text = { Text(item.description) },
            confirmButton = {
                TextButton(onClick = {
                    deleting = false
                    execute {
                        updateStickers { current -> current.filterNot { it.id == item.id } }
                        selected = null
                    }
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun StickerEditor(
    item: Sticker, adding: Boolean, busy: Boolean, onClose: () -> Unit,
    onDelete: () -> Unit, onSave: (Sticker) -> Unit,
) {
    var url by remember(item) { mutableStateOf(item.url) }
    var description by remember(item) { mutableStateOf(item.description) }
    var group by remember(item) { mutableStateOf(item.group.orEmpty()) }
    var enabled by remember(item) { mutableStateOf(item.enabled) }
    var preview by remember(item) { mutableStateOf(false) }
    val valid = validStickerUrl(url.trim())
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(if (adding) R.string.stickers_add else R.string.edit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!adding) StickerImage(
                    url = item.url, description = item.description,
                    modifier = Modifier.fillMaxWidth().height(140.dp).clickable { preview = true },
                )
                OutlinedTextField(url, { url = it }, label = { Text("URL") }, singleLine = true, isError = url.isNotBlank() && !valid)
                OutlinedTextField(description, { description = it }, label = { Text(stringResource(R.string.stickers_label)) })
                OutlinedTextField(group, { group = it }, singleLine = true, label = { Text(stringResource(R.string.stickers_group)) })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.stickers_enabled), Modifier.weight(1f))
                    Switch(enabled, { enabled = it })
                }
                if (!adding) TextButton(onClick = onDelete, enabled = !busy) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && valid && description.isNotBlank(), onClick = {
                onSave(item.copy(
                    url = url.trim(), description = description.trim(), enabled = enabled,
                    group = group.trim().ifBlank { null },
                ))
            }) { Text(stringResource(R.string.confirm)) }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !busy) { Text(stringResource(R.string.cancel)) } },
    )
    if (preview) StickerPreview(item.url) { preview = false }
}
