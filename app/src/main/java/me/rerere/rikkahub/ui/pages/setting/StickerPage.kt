package me.rerere.rikkahub.ui.pages.setting

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.AppScope
import okhttp3.OkHttpClient
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.StickerImportResult
import me.rerere.rikkahub.data.files.readStickerFile
import me.rerere.rikkahub.data.files.validStickerUrl
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.data.model.normalizeStickerGroupName
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.splitStickerEmotionInput
import me.rerere.rikkahub.service.validateManualStickerEmotionTags
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.InputDialogProperties
import me.rerere.rikkahub.ui.components.ui.StickerDiskCache
import me.rerere.rikkahub.ui.components.ui.inputDialogInsets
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
    val summary = stringResource(R.string.stickers_selected_assistants, assistants.count { it.enableStickers })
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
    var selectedGroup by remember { mutableStateOf<String?>(null) }
    var createGroup by remember { mutableStateOf(false) }
    var groupOptions by remember { mutableStateOf<String?>(null) }
    var renameGroup by remember { mutableStateOf<String?>(null) }
    var deleteGroup by remember { mutableStateOf<String?>(null) }
    var moveIds by remember { mutableStateOf(emptySet<String>()) }
    var emotionStickers by remember { mutableStateOf(emptyList<Sticker>()) }
    var pendingImport by remember { mutableStateOf<StickerImportResult?>(null) }
    var importGroupAtLaunch by remember { mutableStateOf<String?>(null) }
    val groups = remember(settings.stickers, settings.stickerGroups) {
        resolvedStickerGroups(settings.stickers, settings.stickerGroups)
    }
    val visibleStickers = remember(settings.stickers, selectedGroup) {
        val group = selectedGroup
        if (group == null) settings.stickers
        else settings.stickers.filter { normalizeStickerGroupName(it.group).orEmpty() == group }
    }
    val visibleOrder = remember(visibleStickers) { visibleStickers.map(Sticker::id) }
    val visibleIds = remember(visibleOrder) { visibleOrder.toSet() }
    val checkedIds = remember(selection, visibleIds) { selection.intersect(visibleIds) }
    val latestCheckedIds by rememberUpdatedState(checkedIds)
    val grid = rememberLazyGridState()
    LaunchedEffect(groups) {
        if (selectedGroup?.takeIf { it.isNotEmpty() }?.let { it !in groups } == true) {
            selectedGroup = null
            selection = emptySet()
        }
    }

    fun selectGroup(group: String?) {
        selectedGroup = group
        selection = emptySet()
    }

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

    suspend fun updateStickerSettings(transform: (Settings) -> Settings) {
        var discarded = emptySet<String>()
        store.update { latest ->
            val updated = transform(latest)
            discarded = latest.stickers.map(Sticker::url).toSet() - updated.stickers.map(Sticker::url).toSet()
            updated
        }
        if (discarded.isNotEmpty()) appScope.launch(Dispatchers.IO) {
            discarded.forEach { url ->
                launch { cleanupSticker(url) }
            }
        }
    }

    fun reportImport(result: StickerImportResult, count: Int) {
        val batch = result.batch
        val report = context.getString(R.string.stickers_report, count, batch.items.size - count, batch.invalid)
        Toast.makeText(context, report, Toast.LENGTH_LONG).show()
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) execute {
            val result = withContext(Dispatchers.IO) { readStickerFile(context, uri) }
            if (result.batch.newItems(store.settingsFlowRaw.first().stickers).isEmpty()) {
                reportImport(result, 0)
            } else {
                pendingImport = result
            }
        }
    }

    fun finishImport(result: StickerImportResult, destination: StickerGroupDestination) {
        execute {
            val added = store.insertStickers(result.batch, destination.name, destination.keepFileGroups)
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
            reportImport(result, added.size)
            if (added.isNotEmpty()) {
                val imported = added.map { normalizeStickerGroupName(it.group).orEmpty() }.distinct()
                selectGroup(imported.singleOrNull())
            }
            pendingImport = null
        }
    }

    fun deleteBatch(ids: Set<String>) {
        execute {
            updateStickerSettings { it.copy(stickers = it.stickers.deleteSelectedStickers(ids)) }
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
                    enabled = !busy && (managing || visibleIds.isNotEmpty()),
                    onClick = { if (managing) finishSelection() else managing = true },
                ) { Text(stringResource(if (managing) R.string.cancel else R.string.stickers_manage)) }
            },
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
            if (managing) {
                val allSelected = visibleIds.isNotEmpty() && checkedIds.size == visibleIds.size
                val actionable = !busy && checkedIds.isNotEmpty()
                val buttonPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    TextButton(
                        enabled = !busy && visibleIds.isNotEmpty(),
                        onClick = { selection = if (allSelected) emptySet() else visibleIds },
                        contentPadding = buttonPadding,
                    ) { Text(stringResource(if (allSelected) R.string.stickers_clear else R.string.stickers_select_all)) }
                    TextButton(enabled = actionable, onClick = { moveIds = checkedIds }, contentPadding = buttonPadding) {
                        Text(stringResource(R.string.stickers_group_move))
                    }
                    TextButton(
                        enabled = actionable,
                        onClick = { emotionStickers = visibleStickers.filter { it.id in checkedIds } },
                        contentPadding = buttonPadding,
                    ) {
                        Text(stringResource(R.string.stickers_ai_emotion_action))
                    }
                    TextButton(
                        enabled = actionable,
                        onClick = {
                            checkedIds.forEach { reloads[it] = (reloads[it] ?: 0) + 1 }
                            finishSelection()
                        },
                        contentPadding = buttonPadding,
                    ) { Text(stringResource(R.string.stickers_reload)) }
                    TextButton(
                        enabled = actionable,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = { deleteIds = checkedIds },
                        contentPadding = buttonPadding,
                    ) { Text(stringResource(R.string.delete)) }
                }
                StickerHintBubble {
                    Text(
                        stringResource(R.string.stickers_drag_selection_tip),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else {
                StickerAssistants(settings.assistants, enabled = !settings.init && !busy) { id ->
                    vm.updateSettings { it.copy(assistants = it.assistants.toggleStickerAccess(id)) }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(modifier = Modifier.weight(1f), enabled = !busy && !settings.init, onClick = {
                        adding = true
                        selected = Sticker(url = "", description = "", group = selectedGroup?.takeIf { it.isNotEmpty() })
                    }) { Text(stringResource(R.string.stickers_add)) }
                    OutlinedButton(modifier = Modifier.weight(1f), enabled = !busy && !settings.init, onClick = {
                        importGroupAtLaunch = selectedGroup
                        picker.launch(arrayOf("*/*"))
                    }) { Text(stringResource(R.string.stickers_import)) }
                }
                StickerDescriptionTip()
            }
            StickerGroupBar(
                stickers = settings.stickers,
                groups = groups,
                selectedGroup = selectedGroup,
                enabled = !busy && !settings.init,
                onSelect = ::selectGroup,
                onGroupOptions = { groupOptions = it },
                onCreate = { createGroup = true },
            )
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (visibleStickers.isEmpty() && selectedGroup != null) {
                Text(
                    stringResource(R.string.stickers_group_empty),
                    modifier = Modifier.padding(vertical = 16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                state = grid,
                modifier = if (managing && !busy) {
                    Modifier.stickerDragSelection(grid, visibleOrder, scope, { latestCheckedIds }) { selection = it }
                } else Modifier,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(visibleStickers, key = Sticker::id) { sticker ->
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
    if (emotionStickers.isNotEmpty()) StickerEmotionBatchDialog(
        stickers = emotionStickers,
        settings = settings,
        onDismiss = { emotionStickers = emptyList() },
        onSaved = {
            emotionStickers = emptyList()
            finishSelection()
        },
    )
    if (createGroup || renameGroup != null) {
        val previous = renameGroup
        fun closeGroupName() {
            createGroup = false
            renameGroup = null
        }
        StickerGroupNameDialog(
            oldName = previous,
            groups = groups,
            onDismiss = { if (!busy) closeGroupName() },
            enabled = !busy,
        ) { name ->
            execute {
                var saved = false
                updateStickerSettings { current ->
                    if (previous == null) {
                        val updated = createStickerGroup(current.stickerGroups, current.stickers, name)
                        saved = updated != null
                        if (updated == null) current else current.copy(stickerGroups = updated)
                    } else {
                        val updated = renameStickerGroup(current.stickers, current.stickerGroups, previous, name)
                        saved = updated != null
                        if (updated == null) current else current.copy(stickers = updated.first, stickerGroups = updated.second)
                    }
                }
                if (saved) {
                    if (previous == null || selectedGroup == previous) selectGroup(name)
                    closeGroupName()
                } else {
                    Toast.makeText(context, R.string.stickers_group_duplicate, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    groupOptions?.let { group ->
        AlertDialog(
            onDismissRequest = { groupOptions = null },
            title = { Text(group) },
            confirmButton = {
                TextButton(onClick = {
                    groupOptions = null
                    renameGroup = group
                }) {
                    Text(stringResource(R.string.stickers_group_rename))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    groupOptions = null
                    deleteGroup = group
                }) {
                    Text(stringResource(R.string.stickers_group_delete))
                }
            },
        )
    }
    deleteGroup?.let { group ->
        val count = settings.stickers.count { normalizeStickerGroupName(it.group) == group }
        fun removeGroup(withStickers: Boolean) {
            execute {
                updateStickerSettings { current ->
                    val (stickers, savedGroups) = deleteStickerGroup(current.stickers, current.stickerGroups, group, withStickers)
                    current.copy(stickers = stickers, stickerGroups = savedGroups)
                }
                if (selectedGroup == group) selectGroup(null)
                deleteGroup = null
            }
        }
        AlertDialog(
            onDismissRequest = { if (!busy) deleteGroup = null },
            title = { Text(stringResource(R.string.stickers_group_delete)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.stickers_group_delete_summary, group, count))
                    if (count > 0) {
                        TextButton(
                            enabled = !busy,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            onClick = { removeGroup(withStickers = true) },
                        ) { Text(stringResource(R.string.stickers_group_delete_with, count)) }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { removeGroup(withStickers = false) }) {
                    Text(stringResource(R.string.stickers_group_delete_only))
                }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { deleteGroup = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (moveIds.isNotEmpty()) StickerMoveGroupDialog(
        groups = groups,
        activeGroup = selectedGroup,
        onDismiss = { if (!busy) moveIds = emptySet() },
        enabled = !busy,
    ) { target ->
        val ids = moveIds
        execute {
            updateStickerSettings { current ->
                val (stickers, savedGroups) = moveStickersToGroup(current.stickers, current.stickerGroups, ids, target)
                current.copy(stickers = stickers, stickerGroups = savedGroups)
            }
            moveIds = emptySet()
            finishSelection()
        }
    }
    pendingImport?.let { result ->
        val additions = remember(result, settings.stickers) { result.batch.newItems(settings.stickers).size }
        StickerImportGroupDialog(
            result = result,
            groups = groups,
            activeGroup = importGroupAtLaunch,
            additions = additions,
            onDismiss = { if (!busy) pendingImport = null },
            enabled = !busy,
        ) { destination ->
            finishImport(result, destination)
        }
    }
    if (deleteIds.isNotEmpty()) AlertDialog(
        onDismissRequest = { deleteIds = emptySet() },
        title = { Text(stringResource(R.string.stickers_delete_many, deleteIds.size)) },
        confirmButton = {
            TextButton(onClick = {
                deleteBatch(deleteIds)
                deleteIds = emptySet()
            }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = { deleteIds = emptySet() }) { Text(stringResource(R.string.cancel)) }
        },
    )
    selected?.let { item ->
        StickerEditor(item, adding, busy, groups, onClose = { selected = null }, onDelete = { deleting = true }) { updated ->
            execute {
                var saved = false
                updateStickerSettings { latest ->
                    val list = latest.stickers.saveSticker(updated, adding, updated.emotionTags != item.emotionTags)
                    saved = list != null
                    if (list == null) latest
                    else latest.copy(stickers = list, stickerGroups = resolvedStickerGroups(list, latest.stickerGroups))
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
                        updateStickerSettings { current -> current.copy(stickers = current.stickers.filterNot { it.id == item.id }) }
                        selected = null
                    }
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun StickerHintBubble(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        content = content,
    )
}

@Composable
private fun StickerDescriptionTip() {
    var expanded by rememberSaveable { mutableStateOf(false) }
    StickerHintBubble {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable { expanded = !expanded }
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.stickers_description_tip_title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    stringResource(if (expanded) R.string.stickers_tip_collapse else R.string.stickers_tip_expand),
                    modifier = Modifier.size(18.dp),
                )
            }
            if (expanded) Text(
                stringResource(R.string.stickers_description_tip_body),
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun StickerEditor(
    item: Sticker, adding: Boolean, busy: Boolean, groups: List<String>, onClose: () -> Unit,
    onDelete: () -> Unit, onSave: (Sticker) -> Unit,
) {
    var url by remember(item) { mutableStateOf(item.url) }
    var description by remember(item) { mutableStateOf(item.description) }
    var group by remember(item) { mutableStateOf(normalizeStickerGroupName(item.group).orEmpty()) }
    var tags by remember(item) { mutableStateOf(item.emotionTags) }
    var tagInput by remember(item) { mutableStateOf("") }
    var editingTag by remember(item) { mutableStateOf<String?>(null) }
    var preview by remember(item) { mutableStateOf(false) }
    val valid = validStickerUrl(url.trim())
    val pendingTags = if (tagInput.isBlank()) tags else validateManualStickerEmotionTags(
        tags.filterNot { it == editingTag } + splitStickerEmotionInput(tagInput),
    )
    val tagsForSave = pendingTags?.let {
        if (it == item.emotionTags) it else validateManualStickerEmotionTags(it)
    }
    fun addTags() {
        if (tagInput.isBlank() || pendingTags == null) return
        tags = pendingTags
        tagInput = ""
        editingTag = null
    }
    AlertDialog(
        modifier = Modifier.inputDialogInsets(),
        properties = InputDialogProperties,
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
                StickerEmotionFields(
                    tags = tags,
                    editingTag = editingTag,
                    text = tagInput,
                    invalid = tagsForSave == null,
                    busy = busy,
                    onTextChange = { tagInput = it },
                    onEdit = { tag ->
                        editingTag = tag
                        tagInput = tag
                    },
                    onRemove = { tag ->
                        tags = tags.filterNot { it == tag }
                        if (editingTag == tag) {
                            editingTag = null
                            tagInput = ""
                        }
                    },
                    onAdd = ::addTags,
                )
                StickerEditorGroupField(group, { group = it }, groups)
                if (!adding) TextButton(onClick = onDelete, enabled = !busy) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && valid && description.isNotBlank() && tagsForSave != null, onClick = {
                val savedTags = tagsForSave ?: return@TextButton
                onSave(item.copy(
                    url = url.trim(), description = description.trim(), emotionTags = savedTags,
                    group = group.trim().ifBlank { null },
                ))
            }) { Text(stringResource(R.string.confirm)) }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !busy) { Text(stringResource(R.string.cancel)) } },
    )
    if (preview) StickerPreview(item.url) { preview = false }
}

@Composable
private fun StickerEmotionFields(
    tags: List<String>,
    editingTag: String?,
    text: String,
    invalid: Boolean,
    busy: Boolean,
    onTextChange: (String) -> Unit,
    onEdit: (String) -> Unit,
    onRemove: (String) -> Unit,
    onAdd: () -> Unit,
) {
    if (tags.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        tags.forEach { tag ->
            InputChip(
                selected = editingTag == tag,
                onClick = { onEdit(tag) },
                enabled = !busy,
                label = { Text(tag) },
                trailingIcon = {
                    Icon(
                        HugeIcons.Cancel01,
                        stringResource(R.string.stickers_emotion_remove, tag),
                        Modifier.clickable(enabled = !busy) { onRemove(tag) }.padding(4.dp).size(16.dp),
                    )
                },
            )
        }
    }
    OutlinedTextField(
        value = text,
        onValueChange = onTextChange,
        modifier = Modifier.fillMaxWidth(),
        enabled = !busy,
        label = { Text(stringResource(R.string.stickers_emotion_tags)) },
        placeholder = { Text(stringResource(R.string.stickers_emotion_placeholder)) },
        isError = invalid,
        supportingText = if (invalid) { { Text(stringResource(R.string.stickers_emotion_limit)) } } else null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (!invalid) onAdd() }),
        trailingIcon = {
            IconButton(onClick = onAdd, enabled = !busy && !invalid && text.isNotBlank()) {
                Icon(HugeIcons.Add01, stringResource(R.string.stickers_emotion_add))
            }
        },
    )
}
