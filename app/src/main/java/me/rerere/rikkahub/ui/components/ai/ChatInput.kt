package me.rerere.rikkahub.ui.components.ai

import android.net.Uri
import android.text.format.DateFormat
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import me.rerere.rikkahub.ui.theme.liquidGlassChrome
import me.rerere.rikkahub.ui.theme.LocalLiquidGlass
import androidx.compose.runtime.CompositionLocalProvider
import me.rerere.rikkahub.ui.theme.LocalLiquidGlassWorkspace
import me.rerere.rikkahub.ui.theme.LocalLiquidGlassHaze
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.dokar.sonner.ToastType
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.blurEffect
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.blur.materials.HazeMaterials
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.supportsAudioInput
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.hugeicons.stroke.Voice
import me.rerere.hugeicons.stroke.Keyboard
import me.rerere.common.android.appTempFolder
import androidx.compose.ui.res.painterResource
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.FullScreen
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.message.MessageQuotePreviewBar
import me.rerere.rikkahub.ui.hooks.ImageReattachment
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getQuickMessagesOfAssistant
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.compressionFor
import me.rerere.rikkahub.service.inheritedCompressionRevision
import me.rerere.rikkahub.service.withSavedWindow
import me.rerere.rikkahub.data.model.canUndoCompression
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.service.resolveCompressionContextBudget
import me.rerere.rikkahub.service.currentCompressionContextTokens
import me.rerere.rikkahub.service.estimateStaticContextOverheadTokens
import me.rerere.rikkahub.service.chatModelSafetyTriggerTokens
import me.rerere.rikkahub.service.effectiveAutoCompressionTriggerTokens
import me.rerere.rikkahub.ui.components.ui.ImageSourcePickerDialog
import me.rerere.rikkahub.ui.components.ui.KeepScreenOn
import me.rerere.rikkahub.ui.components.ui.LocalAlbumPickerDialog
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.isAllowedFileType
import org.koin.compose.koinInject
import java.io.File
import java.util.Date
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

enum class ExpandState {
    Collapsed, Files,
}

@Composable
fun ChatInput(
    state: ChatInputState,
    importScope: CoroutineScope,
    loading: Boolean,
    conversation: Conversation,
    settings: Settings,
    mcpManager: McpManager,
    hazeState: HazeState,
    enableSearch: Boolean,
    onToggleSearch: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onUpdateChatModel: (Model) -> Unit,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    onUpdateSearchService: (Int) -> Unit,
    onSaveCompression: (targetKey: String, config: AutoCompressConfig, asDefault: Boolean, clearRevision: Uuid?, compressNow: Boolean) -> Job,
    onUndoCompression: () -> Job,
    compressionBusy: Boolean,
    showCompressDialog: Boolean,
    requireCompressionSetup: Boolean,
    onShowCompressDialogChange: (Boolean) -> Unit,
    onOpenCompressDialog: () -> Unit,
    compressSuggestedContextTokens: Int? = null,
    forceShowManualContextField: Boolean = false,
    onCancelClick: () -> Unit,
    onSendClick: () -> Unit,
    onLongSendClick: () -> Unit,
) {
    val toaster = LocalToaster.current
    val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
    val compressionChatModel = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
    val autoCompressConfig = assistant.compressionFor(conversation)
    val compressionBudget = remember(settings, compressionChatModel, autoCompressConfig) {
        resolveCompressionContextBudget(settings, compressionChatModel, autoCompressConfig)
    }
    val compressionTrigger = effectiveAutoCompressionTriggerTokens(
        compressionBudget, chatModelSafetyTriggerTokens(compressionChatModel), autoCompressConfig,
    )
    val context = LocalContext.current
    val compressionUsedTokens by produceState(
        0L,
        conversation,
        assistant,
        settings.modeInjections,
        settings.lorebooks,
        settings.mcpServers,
    ) {
        value = withContext(Dispatchers.Default) {
            val overhead = estimateStaticContextOverheadTokens(settings, assistant, conversation, context)
            currentCompressionContextTokens(conversation, overhead, context)
        }
    }
    val liquidGlass = LocalLiquidGlass.current.enabled
    val hazeTintColor = MaterialTheme.colorScheme.surfaceContainerLow
    val inputHazeStyle = HazeMaterials.thin(containerColor = hazeTintColor)
    val filesHazeStyle = HazeMaterials.thin()

    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    fun sendMessage() {
        if (!loading && state.pendingFileImports > 0) return
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        if (loading) onCancelClick() else onSendClick()
    }

    fun sendMessageWithoutAnswer() {
        if (!loading && state.pendingFileImports > 0) return
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        if (loading) onCancelClick() else onLongSendClick()
    }

    var expand by remember { mutableStateOf(ExpandState.Collapsed) }
    var showStickers by remember(conversation.id, state.editingMessage) { mutableStateOf(false) }
    val canPickSticker = assistant.enableStickers && state.allowsStickerSelection() && !settings.init
    if (showStickers && canPickSticker) {
        StickerPicker(
            stickers = settings.stickers,
            savedGroups = settings.stickerGroups,
            onDismiss = { showStickers = false },
            onPick = {
                showStickers = false
                state.addSticker(it)
            },
        )
    } else if (showStickers) {
        LaunchedEffect(Unit) { showStickers = false }
    }
    var showInjectionSheet by remember { mutableStateOf(false) }
    var showImageSourcePicker by remember { mutableStateOf(false) }
    var replacement by remember(state) { mutableStateOf<ImageReattachment?>(null) }
    LaunchedEffect(state.reattachRequest) {
        state.reattachRequest?.let {
            replacement = it
            showImageSourcePicker = true
            state.reattachRequest = null
        }
    }
    var showLocalAlbumPicker by remember { mutableStateOf(false) }
    var voiceInputMode by remember(conversation.id) { mutableStateOf(false) }
    var showAudioSelfCheckDialog by remember(conversation.id) { mutableStateOf(false) }
    LaunchedEffect(state.isEditing()) {
        if (state.isEditing()) {
            voiceInputMode = false
            showAudioSelfCheckDialog = false
        }
    }
    val settingsStore: SettingsStore = koinInject()
    fun dismissExpand() {
        expand = ExpandState.Collapsed
        showInjectionSheet = false
        onShowCompressDialogChange(false)
    }

    fun expandToggle(type: ExpandState) {
        if (expand == type) {
            dismissExpand()
        } else {
            focusManager.clearFocus()
            keyboardController?.hide()
            expand = type
        }
    }

    val filesManager: FilesManager = koinInject()

    suspend fun <T> withFileImport(block: suspend () -> T): T {
        state.beginFileImport()
        try {
            return block()
        } finally {
            state.finishFileImport()
        }
    }

    fun importChatFiles(uris: List<Uri>, onImported: (List<Uri>) -> Unit) {
        importScope.launch {
            onImported(withFileImport { filesManager.createChatFilesByContentsOnIo(uris) })
        }
    }

    // Camera launcher
    var cameraOutputUri by remember { mutableStateOf<Uri?>(null) }
    var cameraOutputFile by remember { mutableStateOf<File?>(null) }
    val (_, launchCameraCrop) = useCropLauncher(
        scope = importScope,
        onCroppedImageReady = { croppedUri ->
            state.addImages(withFileImport {
                filesManager.createChatFilesByContentsOnIo(listOf(croppedUri))
            })
            dismissExpand()
        },
        onCleanup = {
            cameraOutputFile?.delete()
            cameraOutputFile = null
            cameraOutputUri = null
        }
    )
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captureSuccessful ->
        if (captureSuccessful && cameraOutputUri != null) {
            if (settings.displaySetting.skipCropImage) {
                val capturedUri = cameraOutputUri!!
                val capturedFile = cameraOutputFile
                importChatFiles(listOf(capturedUri)) { localUris ->
                    state.addImages(localUris)
                    capturedFile?.delete()
                    if (cameraOutputFile == capturedFile) {
                        cameraOutputFile = null
                        cameraOutputUri = null
                    }
                    dismissExpand()
                }
            } else {
                launchCameraCrop(cameraOutputUri!!)
            }
        } else {
            cameraOutputFile?.delete()
            cameraOutputFile = null
            cameraOutputUri = null
        }
    }
    val onLaunchCamera: () -> Unit = {
        cameraOutputFile = context.cacheDir.resolve("camera_${Uuid.random()}.jpg")
        cameraOutputUri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", cameraOutputFile!!
        )
        cameraLauncher.launch(cameraOutputUri!!)
    }

    // Image picker launcher
    var preCropTempFile by remember { mutableStateOf<File?>(null) }
    fun addSelectedImages(uris: List<Uri>, request: ImageReattachment?) {
        if (uris.isEmpty()) return
        state.addImages(uris)
        request?.let(state::finishReattachment)
        dismissExpand()
    }
    val (_, launchImageCrop) = useCropLauncher(
        scope = importScope,
        onCroppedImageReady = { croppedUri ->
            val request = replacement
            replacement = null
            addSelectedImages(withFileImport {
                filesManager.createChatFilesByContentsOnIo(listOf(croppedUri))
            }, request)
        },
        onCleanup = {
            preCropTempFile?.delete()
            preCropTempFile = null
        }
    )
    fun handleSelectedImages(selectedUris: List<Uri>) {
        if (selectedUris.isEmpty()) {
            replacement = null
            Log.d("ImagePickButton", "No images selected")
            return
        }
        Log.d("ImagePickButton", "Selected URIs: $selectedUris")
        if (settings.displaySetting.skipCropImage || selectedUris.size != 1) {
            val request = replacement
            replacement = null
            importChatFiles(selectedUris) { addSelectedImages(it, request) }
            return
        }
        val tempFile = File(context.appTempFolder, "pick_temp_${System.currentTimeMillis()}.jpg")
        importScope.launch {
            withFileImport {
                try {
                    withContext(Dispatchers.IO) {
                        val input = context.contentResolver.openInputStream(selectedUris.first())
                            ?: error("Failed to open selected image")
                        input.use {
                            tempFile.outputStream().use { output -> it.copyTo(output) }
                        }
                    }
                    preCropTempFile = tempFile
                    launchImageCrop(tempFile.toUri())
                } catch (error: kotlinx.coroutines.CancellationException) {
                    tempFile.delete()
                    throw error
                } catch (error: Exception) {
                    tempFile.delete()
                    Log.e("ImagePickButton", "Failed to copy image to temp, falling back", error)
                    launchImageCrop(selectedUris.first())
                }
            }
        }
    }
    val imagePickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            handleSelectedImages(selectedUris)
        }

    // Video picker launcher
    val videoPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                importChatFiles(selectedUris) {
                    state.addVideos(it)
                    dismissExpand()
                }
            }
        }

    // Audio picker launcher
    val audioPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                importChatFiles(selectedUris) {
                    state.addAudios(it)
                    dismissExpand()
                }
            }
        }

    // File picker launcher
    val filePickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) {
                importScope.launch {
                    withFileImport {
                        val (documents, unsupportedFiles) = withContext(Dispatchers.IO) {
                            val importedDocuments = mutableListOf<UIMessagePart.Document>()
                            val unsupportedNames = mutableListOf<String>()
                            uris.forEach { uri ->
                                val fileName = filesManager.getFileNameFromUri(uri) ?: "file"
                                val mime = filesManager.getFileMimeType(uri) ?: "text/plain"
                                if (isAllowedFileType(fileName, mime)) {
                                    filesManager.createChatFilesByContents(listOf(uri)).singleOrNull()?.let { localUri ->
                                        importedDocuments.add(
                                            UIMessagePart.Document(
                                                url = localUri.toString(),
                                                fileName = fileName,
                                                mime = mime,
                                            )
                                        )
                                    }
                                } else {
                                    unsupportedNames.add(fileName)
                                }
                            }
                            importedDocuments to unsupportedNames
                        }
                        unsupportedFiles.forEach { fileName ->
                            toaster.show(
                                context.getString(R.string.chat_input_unsupported_file_type, fileName),
                                type = ToastType.Error
                            )
                        }
                        if (documents.isNotEmpty()) {
                            state.addFiles(documents)
                            dismissExpand()
                        }
                    }
                }
            }
        }

    // Collapse when ime is visible
    val imeVisile = WindowInsets.isImeVisible
    LaunchedEffect(imeVisile, showInjectionSheet, showCompressDialog) {
        if (imeVisile && !showInjectionSheet && !showCompressDialog) {
            dismissExpand()
        }
    }

    CompositionLocalProvider(
        LocalLiquidGlass provides LocalLiquidGlassWorkspace.current,
        LocalLiquidGlassHaze provides hazeState,
    ) {
        Surface(
            contentColor = MaterialTheme.colorScheme.onSurface,
            color = if (liquidGlass || assistant.background != null) Color.Transparent else MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = modifier
                    .imePadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.largeIncreased)
                        .then(
                            if (liquidGlass) Modifier.liquidGlassChrome(MaterialTheme.shapes.largeIncreased, hazeState)
                            else if (settings.displaySetting.enableBlurEffect) Modifier.hazeEffect(
                                state = hazeState
                            ) {
                                blurEffect {
                                    style = inputHazeStyle
                                }
                            }
                            else Modifier
                        ),
                    shape = MaterialTheme.shapes.largeIncreased,
                    tonalElevation = 0.dp,
                    border = if (liquidGlass) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                    color = if (liquidGlass || settings.displaySetting.enableBlurEffect) Color.Transparent else hazeTintColor,
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        state.quotedMessage?.let { quote ->
                            MessageQuotePreviewBar(quote, assistant.name) { state.quotedMessage = null }
                        }
                        if (state.messageContent.isNotEmpty() || state.pendingStickers.isNotEmpty()) {
                            MediaFileInputRow(state = state)
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (!state.isEditing()) {
                                Surface(
                                    onClick = {
                                        if (voiceInputMode) {
                                            voiceInputMode = false
                                        } else if (compressionChatModel?.supportsAudioInput() == true) {
                                            focusManager.clearFocus(force = true)
                                            keyboardController?.hide()
                                            voiceInputMode = true
                                        } else {
                                            showAudioSelfCheckDialog = true
                                        }
                                    },
                                    modifier = Modifier.size(36.dp),
                                    shape = CircleShape,
                                    color = if (voiceInputMode) MaterialTheme.colorScheme.secondaryContainer
                                    else Color.Transparent,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = if (voiceInputMode) HugeIcons.Keyboard else HugeIcons.Voice,
                                            contentDescription = if (voiceInputMode) "切换文字输入" else "切换语音输入",
                                            modifier = Modifier.size(19.dp),
                                            tint = if (voiceInputMode) MaterialTheme.colorScheme.onSecondaryContainer
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                            Box(modifier = Modifier.weight(1f)) {
                                if (voiceInputMode && !state.isEditing()) {
                                    VoiceHoldToTalkBar(
                                        enabled = !loading && state.pendingFileImports == 0,
                                        onRecorded = { file ->
                                            state.addAudios(listOf(file.toUri()))
                                            dismissExpand()
                                            onSendClick()
                                        },
                                        modifier = Modifier.padding(vertical = 2.dp),
                                    )
                                } else {
                                    TextInputRow(
                                        state = state,
                                        importScope = importScope,
                                        onSendMessage = { sendMessage() },
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(0.dp)
                            ) {
                                // Model Picker
                                ModelSelector(
                                    modelId = assistant.chatModelId ?: settings.chatModelId,
                                    providers = settings.providers,
                                    onSelect = {
                                        onUpdateChatModel(it)
                                        dismissExpand()
                                    },
                                    type = ModelType.CHAT,
                                    onlyIcon = true,
                                    compact = true,
                                    modifier = Modifier,
                                )

                                // Search
                                val enableSearchMsg = stringResource(R.string.web_search_enabled)
                                val disableSearchMsg = stringResource(R.string.web_search_disabled)
                                val chatModel = compressionChatModel
                                val chatProvider = chatModel?.findProvider(settings.providers)
                                SearchPickerButton(
                                    enableSearch = enableSearch,
                                    settings = settings,
                                    onToggleSearch = { enabled ->
                                        onToggleSearch(enabled)
                                        toaster.show(
                                            message = if (enabled) enableSearchMsg else disableSearchMsg,
                                            duration = 1.seconds,
                                            type = if (enabled) {
                                                ToastType.Success
                                            } else {
                                                ToastType.Normal
                                            }
                                        )
                                    },
                                    onUpdateSearchService = onUpdateSearchService,
                                    model = chatModel,
                                    provider = chatProvider,
                                    compact = true,
                                )

                                if (assistant.enableStickers) {
                                    ActionIconButton(
                                        enabled = canPickSticker,
                                        modifier = Modifier.size(48.dp),
                                        onClick = {
                                            dismissExpand()
                                            keyboardController?.hide()
                                            showStickers = true
                                        },
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_sticker_smile),
                                            contentDescription = stringResource(R.string.sticker_picker_open),
                                        )
                                    }
                                }
                                SubscriptionQuotaButton(model = compressionChatModel, compact = true)
                                CompressionProgressButton(
                                    isSettingsReady = !settings.init,
                                    budget = compressionBudget,
                                    usedTokens = compressionUsedTokens,
                                    triggerTokens = compressionTrigger,
                                    onClick = { dismissExpand(); onOpenCompressDialog() },
                                )
                            }
                            Spacer(Modifier.width(8.dp))

                            ActionIconButton(
                                onClick = {
                                    expandToggle(ExpandState.Files)
                                }) {
                                Icon(
                                    imageVector = if (expand == ExpandState.Files) HugeIcons.Cancel01 else HugeIcons.Add01,
                                    contentDescription = stringResource(R.string.more_options)
                                )
                            }

                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .combinedClickable(
                                        enabled = loading || (!state.isEmpty() && state.pendingFileImports == 0),
                                        onClick = {
                                            dismissExpand()
                                            sendMessage()
                                        }, onLongClick = {
                                            dismissExpand()
                                            sendMessageWithoutAnswer()
                                        }
                                    )
                            ) {
                                val canSend = !state.isEmpty() && state.pendingFileImports == 0
                                val containerColor = when {
                                    loading -> MaterialTheme.colorScheme.errorContainer
                                    !canSend -> MaterialTheme.colorScheme.surfaceContainerHigh
                                    else -> MaterialTheme.colorScheme.primary
                                }
                                val contentColor = when {
                                    loading -> MaterialTheme.colorScheme.onErrorContainer
                                    !canSend -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                    else -> MaterialTheme.colorScheme.onPrimary
                                }
                                Surface(
                                    modifier = Modifier.size(38.dp),
                                    shape = CircleShape,
                                    color = containerColor,
                                    content = {})
                                if (loading) {
                                    KeepScreenOn()
                                    Icon(
                                        imageVector = HugeIcons.Cancel01,
                                        contentDescription = stringResource(R.string.stop),
                                        tint = contentColor,
                                        modifier = Modifier.size(18.dp)
                                    )
                                } else {
                                    Icon(
                                        imageVector = HugeIcons.ArrowUp02,
                                        contentDescription = stringResource(R.string.send),
                                        tint = contentColor,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Expanded content
                Box(
                    modifier = Modifier
                        .animateContentSize(animationSpec = tween(240))
                        .fillMaxWidth()
                ) {
                    BackHandler(
                        enabled = expand != ExpandState.Collapsed,
                    ) {
                        dismissExpand()
                    }
                    // The dialogs are hosted by FilesPicker and need to survive their own keyboard.
                    if (expand == ExpandState.Files && (!imeVisile || showInjectionSheet || showCompressDialog)) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(20.dp))
                                .then(
                                    if (liquidGlass) Modifier.liquidGlassChrome(RoundedCornerShape(20.dp), hazeState)
                                    else if (settings.displaySetting.enableBlurEffect) Modifier.hazeEffect(
                                        state = hazeState
                                    ) {
                                        blurEffect {
                                            style = filesHazeStyle
                                        }
                                    }
                                    else Modifier
                                ),
                            shape = RoundedCornerShape(20.dp),
                            tonalElevation = 0.dp,
                            color = if (liquidGlass || settings.displaySetting.enableBlurEffect) Color.Transparent else hazeTintColor,
                        ) {
                            FilesPicker(
                                chatModel = compressionChatModel,
                                conversation = conversation,
                                state = state,
                                assistant = assistant,
                                mcpManager = mcpManager,
                                onUpdateAssistant = onUpdateAssistant,
                                onUpdateConversation = onUpdateConversation,
                                showInjectionSheet = showInjectionSheet,
                                onShowInjectionSheetChange = { showInjectionSheet = it },
                                onOpenCompressDialog = { dismissExpand(); onOpenCompressDialog() },
                                onTakePic = onLaunchCamera,
                                onPickImage = {
                                    replacement = null
                                    showImageSourcePicker = true
                                },
                                onPickVideo = { videoPickerLauncher.launch("video/*") },
                                onPickAudio = { audioPickerLauncher.launch("audio/*") },
                                onPickFile = { filePickerLauncher.launch(arrayOf("*/*")) },
                            )
                        }
                    }
                }
            }
        }
    }
    if (showCompressDialog) {
        // Overflow feedback corrects the chat model's limit even when compression uses another model.
        val dialogBudget = if (forceShowManualContextField) {
            resolveCompressionContextBudget(
                settings.copy(compressModelId = null, compressOpenAIConfig = settings.compressOpenAIConfig.copy(enabled = false)),
                compressionChatModel,
            )
        } else compressionBudget
        val dialogTrigger = effectiveAutoCompressionTriggerTokens(
            dialogBudget, chatModelSafetyTriggerTokens(compressionChatModel), autoCompressConfig,
        )
        val dialogManualContextLength = dialogBudget.modelContextTokens.takeIf {
            dialogBudget.hasManualContextLength || dialogBudget.isAutoResolved
        }
        key(conversation.id, assistant.id, dialogBudget.targetKey, forceShowManualContextField, compressSuggestedContextTokens) {
            val inheritedRevision = remember { assistant.inheritedCompressionRevision(conversation) }
            CompressContextDialog(
                initialAsDefault = inheritedRevision != null,
                required = requireCompressionSetup,
                autoCompressConfig = autoCompressConfig,
                budget = dialogBudget,
                usedTokens = compressionUsedTokens,
                triggerTokens = dialogTrigger,
                manualContextLength = dialogManualContextLength,
                suggestedContextTokens = compressSuggestedContextTokens,
                forceShowManualContextField = forceShowManualContextField,
                onDismiss = { onShowCompressDialogChange(false) },
                onSave = { config, asDefault, compressNow ->
                    val scoped = config.withSavedWindow(
                        autoCompressConfig, compressionBudget, compressionChatModel, forceShowManualContextField,
                    )
                    onSaveCompression(
                        dialogBudget.targetKey, scoped, asDefault, inheritedRevision.takeUnless { asDefault }, compressNow,
                    )
                },
                timeMode = conversation.compressionTimeMode.takeIf {
                    !requireCompressionSetup || conversation.compressionTimeModeConfirmed
                },
                canUndo = conversation.canUndoCompression && !loading && !compressionBusy,
                busy = loading || compressionBusy,
                onUndo = onUndoCompression,
                chatModelWindow = if (dialogBudget.usesChatModel) {
                    compressionChatModel?.contextLength?.takeIf { it > 0 }
                } else listOfNotNull(
                    compressionBudget.chatWindow, compressionChatModel?.contextLength?.takeIf { it > 0 },
                ).minOrNull(),
            )
        }
    }
    if (showImageSourcePicker) {
        ImageSourcePickerDialog(
            onPhoneGallery = {
                showImageSourcePicker = false
                imagePickerLauncher.launch("image/*")
            },
            onAppAlbum = {
                showImageSourcePicker = false
                showLocalAlbumPicker = true
            },
            onDismiss = { showImageSourcePicker = false; replacement = null },
        )
    }
    if (showLocalAlbumPicker) {
        LocalAlbumPickerDialog(
            maxSelection = 9,
            allowMultiple = true,
            onImagesSelected = { uris ->
                showLocalAlbumPicker = false
                handleSelectedImages(uris)
            },
            onDismiss = { showLocalAlbumPicker = false; replacement = null },
        )
    }
    if (showAudioSelfCheckDialog) {
        val currentModel = compressionChatModel
        val modelName = currentModel?.displayName?.ifBlank { currentModel.modelId }
            ?: currentModel?.modelId ?: "未选择模型"
        AlertDialog(
            onDismissRequest = { showAudioSelfCheckDialog = false },
            title = { Text("当前模型未开启音频输入") },
            text = {
                Text(
                    "当前窗口使用的是「$modelName」，尚未开启“音频”输入。请先自行确认该模型及当前接口确实支持听音频，再选择开启；如果是纯文字模型，请先切换到全模态模型。"
                )
            },
            dismissButton = {
                TextButton(onClick = { showAudioSelfCheckDialog = false }) {
                    Text("取消")
                }
            },
            confirmButton = {
                Button(
                    enabled = currentModel != null,
                    onClick = {
                        val targetId = currentModel?.id
                        showAudioSelfCheckDialog = false
                        if (targetId != null) {
                            importScope.launch {
                                settingsStore.update { latest ->
                                    latest.copy(
                                        providers = latest.providers.map { provider ->
                                            val updatedModels = provider.models.map { m ->
                                                if (m.id == targetId) {
                                                    m.copy(
                                                        inputModalities = (m.inputModalities + Modality.AUDIO).distinct(),
                                                        audioFromApi = true,
                                                    )
                                                } else m
                                            }
                                            if (updatedModels == provider.models) provider
                                            else provider.copyProvider(models = updatedModels)
                                        }
                                    )
                                }
                            }
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            voiceInputMode = true
                        }
                    },
                ) {
                    Text("确认支持并开启")
                }
            },
        )
    }
}

@Composable
private fun ActionIconButton(
    modifier: Modifier = Modifier.size(48.dp),
    enabled: Boolean = true,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = CircleShape,
        tonalElevation = 0.dp,
        color = Color.Transparent,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center
        ) {
            content()
        }
    }
}

@Composable
private fun TextInputRow(
    state: ChatInputState,
    importScope: CoroutineScope,
    onSendMessage: () -> Unit,
) {
    val settings = LocalSettings.current
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val filesManager: FilesManager = koinInject()

    suspend fun <T> withFileImport(block: suspend () -> T): T {
        state.beginFileImport()
        try {
            return block()
        } finally {
            state.finishFileImport()
        }
    }

    fun importChatFiles(uris: List<Uri>, onImported: (List<Uri>) -> Unit) {
        importScope.launch {
            onImported(withFileImport { filesManager.createChatFilesByContentsOnIo(uris) })
        }
    }
    val assistant = settings.getCurrentAssistant()
    val quickMessages = remember(settings.quickMessages, assistant.quickMessageIds) {
        settings.getQuickMessagesOfAssistant(assistant)
    }
    var lockNowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val activeLock = settings.usageReminderState.allLocks()[context.packageName]
    LaunchedEffect(
        settings.usageReminderConfig.lockEnabled,
        activeLock?.source,
        activeLock?.targetPackageName,
        activeLock?.lockedUntilMillis,
    ) {
        lockNowMillis = System.currentTimeMillis()
        activeLock
            ?.takeIf {
                settings.usageReminderConfig.lockEnabled &&
                    it.source == "ai_tool" &&
                    it.targetPackageName == context.packageName &&
                    it.lockedUntilMillis > lockNowMillis
            }
            ?.let { lock ->
                while (lockNowMillis < lock.lockedUntilMillis) {
                    delay((lock.lockedUntilMillis - lockNowMillis).coerceIn(100L, 1_000L))
                    lockNowMillis = System.currentTimeMillis()
                }
            }
    }
    val rikkahubLock = activeLock?.takeIf { lock ->
        settings.usageReminderConfig.lockEnabled &&
        lock.source == "ai_tool" &&
        lock.lockedUntilMillis > lockNowMillis &&
            lock.targetPackageName == context.packageName
    }
    val lockNotice = rikkahubLock?.let { lock ->
        val unlockText = DateFormat.getDateFormat(context).format(Date(lock.lockedUntilMillis)) + " " +
            DateFormat.getTimeFormat(context).format(Date(lock.lockedUntilMillis))
        buildString {
            append("RikkaHub 已锁定到 ")
            append(unlockText)
            if (lock.reason.isNotBlank()) {
                append("\n")
                append(lock.reason)
            }
        }
    }.orEmpty()

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (state.isEditing()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = stringResource(R.string.editing))
                    Spacer(Modifier.weight(1f))
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.cancel_edit),
                        modifier = Modifier.clickable { state.clearInput() }
                    )
                }
            }
        }

        var isFocused by remember { mutableStateOf(false) }
        var isFullScreen by remember { mutableStateOf(false) }
        LaunchedEffect(rikkahubLock != null) {
            if (rikkahubLock != null) {
                isFullScreen = false
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
            }
        }
        val receiveContentListener = remember(
            settings.displaySetting.pasteLongTextAsFile, settings.displaySetting.pasteLongTextThreshold
        ) {
            ReceiveContentListener { transferableContent ->
                when {
                    transferableContent.hasMediaType(MediaType.Image) -> {
                        transferableContent.consume { item ->
                            val uri = item.uri
                            if (uri != null) {
                                importChatFiles(listOf(uri)) { state.addImages(it) }
                            }
                            uri != null
                        }
                    }

                    settings.displaySetting.pasteLongTextAsFile && transferableContent.hasMediaType(MediaType.Text) -> {
                        transferableContent.consume { item ->
                            val text = item.text?.toString()
                            if (text != null && text.length > settings.displaySetting.pasteLongTextThreshold) {
                                importScope.launch {
                                    withFileImport {
                                        val document = withContext(Dispatchers.IO) {
                                            filesManager.createChatTextFile(text)
                                        }
                                        state.addFiles(listOf(document))
                                    }
                                }
                                true
                            } else {
                                false
                            }
                        }
                    }

                    else -> transferableContent
                }
            }
        }
        Box(modifier = Modifier.fillMaxWidth()) {
            TextField(
                state = state.textContent,
                enabled = rikkahubLock == null,
                modifier = Modifier
                    .fillMaxWidth()
                    .contentReceiver(receiveContentListener)
                    .onFocusChanged {
                        isFocused = it.isFocused
                    },
                shape = MaterialTheme.shapes.largeIncreased,
                placeholder = {
                    Text(stringResource(R.string.chat_input_placeholder))
                },
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
                keyboardOptions = KeyboardOptions(
                    imeAction = if (settings.displaySetting.sendOnEnter) ImeAction.Send else ImeAction.Default
                ),
                onKeyboardAction = {
                    if (settings.displaySetting.sendOnEnter && !state.isEmpty() &&
                        state.pendingFileImports == 0 && rikkahubLock == null
                    ) {
                        onSendMessage()
                    }
                },
                colors = TextFieldDefaults.colors().copy(
                    unfocusedIndicatorColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                ),
                trailingIcon = {
                    if (isFocused && rikkahubLock == null) {
                        IconButton(
                            onClick = {
                                isFullScreen = !isFullScreen
                            }) {
                            Icon(HugeIcons.FullScreen, null)
                        }
                    }
                },
                leadingIcon = if (quickMessages.isNotEmpty() && rikkahubLock == null) {
                    {
                        QuickMessageButton(quickMessages = quickMessages, state = state)
                    }
                } else null,
            )
            if (rikkahubLock != null) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .clip(MaterialTheme.shapes.largeIncreased)
                        .clickable {
                            toaster.show(
                                message = lockNotice,
                                duration = 5.seconds,
                                type = ToastType.Normal,
                            )
                        }
                )
            }
        }
        if (isFullScreen) {
            FullScreenEditor(state = state) {
                isFullScreen = false
            }
        }
    }
}

@Composable
private fun QuickMessageButton(
    quickMessages: List<QuickMessage>,
    state: ChatInputState,
) {
    var expanded by remember { mutableStateOf(false) }
    IconButton(
        onClick = {
            expanded = !expanded
        }) {
        Icon(HugeIcons.Zap, null)
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .widthIn(min = 200.dp)
                .width(IntrinsicSize.Min)
        ) {
            quickMessages.forEach { quickMessage ->
                Surface(
                    onClick = {
                        state.appendText(quickMessage.content)
                        expanded = false
                    },
                    color = Color.Transparent,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(8.dp)
                    ) {
                        Text(
                            text = quickMessage.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = quickMessage.content,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FullScreenEditor(
    state: ChatInputState, onDone: () -> Unit
) {
    BasicAlertDialog(
        onDismissRequest = {
            onDone()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding(),
            verticalArrangement = Arrangement.Bottom
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = 800.dp)
                    .fillMaxHeight(0.9f),
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .padding(8.dp)
                        .fillMaxSize(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row {
                        TextButton(
                            onClick = {
                                onDone()
                            }) {
                            Text(stringResource(R.string.chat_page_save))
                        }
                    }
                    TextField(
                        state = state.textContent,
                        modifier = Modifier
                            .padding(bottom = 2.dp)
                            .fillMaxSize(),
                        shape = RoundedCornerShape(32.dp),
                        placeholder = {
                            Text(stringResource(R.string.chat_input_placeholder))
                        },
                        colors = TextFieldDefaults.colors().copy(
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                        ),
                    )
                }
            }
        }
    }
}
