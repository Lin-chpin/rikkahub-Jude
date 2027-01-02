package me.rerere.rikkahub.ui.pages.chat

import android.content.Context
import me.rerere.rikkahub.ui.components.ui.InputDialogProperties
import me.rerere.rikkahub.ui.components.ui.inputDialogInsets
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.mcp.activeMcpTaskRecords
import me.rerere.rikkahub.ui.components.message.mcpTaskTitle
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import me.rerere.rikkahub.service.CompressionSource
import me.rerere.rikkahub.ui.components.ai.formatCompressionTokens
import me.rerere.rikkahub.ui.components.ai.exactCompressionK
import me.rerere.rikkahub.ui.components.ui.RabbitLoadingIndicator
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.currentWindowDpSize
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import me.rerere.rikkahub.ui.theme.LocalLiquidGlass
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.dokar.sonner.ToastType
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDownDouble
import me.rerere.hugeicons.stroke.ArrowUpDouble
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Menu03
import me.rerere.hugeicons.stroke.MessageAdd01
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.hugeicons.stroke.Voice
import me.rerere.rikkahub.service.compressionFor
import me.rerere.rikkahub.service.withEffectiveTime
import me.rerere.rikkahub.service.hasCompleteCompressionFor
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.datastore.withDisplayedAssistant
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.ai.ui.MessageQuote
import me.rerere.rikkahub.ui.components.message.ImageQuoteSession
import me.rerere.rikkahub.ui.components.message.ImagePreviewRequest
import me.rerere.rikkahub.ui.components.message.ImageQuotePreview
import me.rerere.rikkahub.ui.components.message.LocalImageQuoteSession
import me.rerere.rikkahub.ui.hooks.ImageReattachment
import me.rerere.rikkahub.data.model.momentPersonaName
import me.rerere.rikkahub.data.model.momentScopeId
import me.rerere.rikkahub.data.model.personaScopeId
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.UnreadConversationTracker
import me.rerere.rikkahub.data.mcp.mcpTaskRecord
import me.rerere.rikkahub.data.mcp.standaloneMcpTaskRecord
import me.rerere.rikkahub.data.voice.voiceCallRecord
import me.rerere.rikkahub.data.voice.VOICE_CALL_UNAVAILABLE_MESSAGE
import me.rerere.rikkahub.ui.components.ai.ChatInput
import me.rerere.rikkahub.ui.components.ai.UnreadConversationDot
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.service.widgetAnswer
import me.rerere.rikkahub.ui.components.richtext.LocalWidgetAnswer
import me.rerere.rikkahub.ui.components.richtext.LocalInteractiveWidgetEnabled
import me.rerere.rikkahub.ui.components.richtext.LocalInteractiveWidgetSendPrompt
import me.rerere.rikkahub.ui.components.ui.ErrorCardsDisplay
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.hooks.EditStateContent
import me.rerere.rikkahub.ui.hooks.useEditState
import me.rerere.rikkahub.utils.base64Decode
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.UiState
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlin.uuid.Uuid

@Composable
fun ChatPage(
    id: Uuid,
    text: String?,
    files: List<Uri>,
    nodeId: Uuid? = null,
    initialAssistantId: Uuid? = null,
    requestedMomentsScopeId: Uuid? = null,
    onMomentsRouteHandled: (() -> Unit)? = null,
    heartbeatAnswerId: String? = null,
    onHeartbeatAnswerHandled: (String) -> Unit = {},
    jumpRequestId: String? = null,
) {
    val vm: ChatVM = koinViewModel(
        parameters = {
            parametersOf(id.toString(), initialAssistantId)
        }
    )
    val filesManager: FilesManager = koinInject()
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val storedSetting by vm.settings.collectAsStateWithLifecycle()
    val storedConversation by vm.conversation.collectAsStateWithLifecycle()
    val conversation = storedConversation.withEffectiveTime(storedSetting.getAssistantById(storedConversation.assistantId))
    val setting = remember(storedSetting, conversation.assistantId) {
        storedSetting.withDisplayedAssistant(conversation.assistantId)
    }
    val loadingJob by vm.conversationJob.collectAsStateWithLifecycle()
    val processingStatus by vm.processingStatus.collectAsStateWithLifecycle()
    val currentChatModel = remember(setting) { setting.getCurrentChatModel() }
    val errors by vm.errors.collectAsStateWithLifecycle()
    val initialization = vm.conversationInitialization
    val initializationError = (initialization as? UiState.Error)?.error
    val isInitializing = setting.init || initialization !is UiState.Success
    LaunchedEffect(heartbeatAnswerId, initializationError, isInitializing, conversation) {
        val invitationId = heartbeatAnswerId ?: return@LaunchedEffect
        if (initializationError != null || (!isInitializing &&
                vm.conversation.value.currentMessages.pendingIncomingVoiceCall(invitationId = invitationId) == null)
        ) onHeartbeatAnswerHandled(invitationId)
    }
    var momentsVisible by rememberSaveable(id) { mutableStateOf(false) }

    val momentsRoutePending = onMomentsRouteHandled != null
    val displayedMomentsScopeId = if (momentsRoutePending) {
        setting.getAssistantById(conversation.assistantId)?.let(conversation::momentScopeId)
    } else {
        null
    }
    LaunchedEffect(momentsRoutePending, requestedMomentsScopeId, isInitializing, initializationError, displayedMomentsScopeId) {
        val handled = onMomentsRouteHandled ?: return@LaunchedEffect
        if (initializationError != null) {
            handled()
        } else if (!isInitializing) {
            val initializedConversation = vm.conversation.value
            val assistant = setting.getAssistantById(initializedConversation.assistantId)
            val scopeId = assistant?.let(initializedConversation::momentScopeId)
            // Wait until the screen collects the initialized conversation before opening its timeline.
            if (scopeId != displayedMomentsScopeId) return@LaunchedEffect
            if (assistant?.momentsEnabled == true && (requestedMomentsScopeId == null || scopeId == requestedMomentsScopeId)) {
                momentsVisible = true
            }
            handled()
        }
    }

    val routeReady = !isInitializing && conversation.id == id
    val requireCompressionSetup = routeReady &&
        setting.getAssistantById(conversation.assistantId)?.hasCompleteCompressionFor(conversation) == false

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val softwareKeyboardController = LocalSoftwareKeyboardController.current

    // Handle back press when drawer is open
    BackHandler(enabled = drawerState.isOpen) {
        scope.launch {
            drawerState.close()
        }
    }

    // Hide keyboard when drawer is open
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) {
            softwareKeyboardController?.hide()
        }
    }

    val windowAdaptiveInfo = currentWindowDpSize()
    val isBigScreen =
        windowAdaptiveInfo.width > windowAdaptiveInfo.height && windowAdaptiveInfo.width >= 1100.dp

    val inputState = vm.inputState
    LaunchedEffect(inputState) {
        snapshotFlow { inputState.textContent.text.toString() }.collect { inputState.observeWidgetDraft(it) }
    }
    var textHandled by rememberSaveable(id, text) { mutableStateOf(false) }
    var filesHandled by rememberSaveable(id, files) { mutableStateOf(false) }
    LaunchedEffect(inputState, files, text) {
        if (!textHandled) {
            text?.base64Decode()?.takeIf { it.isNotEmpty() }?.let { inputState.appendSharedText(it) }
            textHandled = true
        }
        if (!filesHandled && files.isNotEmpty()) {
            inputState.beginFileImport()
            try {
                val contentTypes = withContext(Dispatchers.IO) {
                    files.mapNotNull { file -> filesManager.getFileMimeType(file) }
                }
                val localFiles = filesManager.createChatFilesByContentsOnIo(files)
                val parts = buildList {
                    localFiles.forEachIndexed { index, file ->
                        val type = contentTypes.getOrNull(index)
                        if (type?.startsWith("image/") == true) {
                            add(UIMessagePart.Image(url = file.toString()))
                        } else if (type?.startsWith("video/") == true) {
                            add(UIMessagePart.Video(url = file.toString()))
                        } else if (type?.startsWith("audio/") == true) {
                            add(UIMessagePart.Audio(url = file.toString()))
                        }
                    }
                }
                inputState.messageContent = inputState.messageContent + parts
                filesHandled = true
            } finally {
                inputState.finishFileImport()
            }
        }
    }

    val chatListState = rememberLazyListState()
    var routeJumpHandled by rememberSaveable(id.toString(), nodeId?.toString(), jumpRequestId) { mutableStateOf(false) }
    val jumpToRouteTarget = nodeId != null && !isInitializing && conversation.id == id && !routeJumpHandled
    LaunchedEffect(nodeId, conversation.messageNodes.size) {
        if (!vm.chatListInitialized && conversation.messageNodes.isNotEmpty()) {
            if (nodeId == null) {
                chatListState.requestScrollToItem(Int.MAX_VALUE)
            }
            vm.chatListInitialized = true
        }
    }

    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalSettings provides setting) {
            when {
                isBigScreen -> {
                    PermanentNavigationDrawer(
                        drawerContent = {
                            ChatDrawerContent(
                                navController = navController,
                                current = conversation,
                                vm = vm,
                                settings = setting
                            )
                        }
                    ) {
                        ChatPageContent(
                            chatReady = routeReady && !momentsRoutePending,
                            requireCompressionSetup = requireCompressionSetup,
                            inputState = inputState,
                            loadingJob = loadingJob,
                            processingStatus = processingStatus,
                            setting = setting,
                            conversation = conversation,
                            drawerState = drawerState,
                            navController = navController,
                            vm = vm,
                            chatListState = chatListState,
                            routeTargetNodeId = nodeId,
                            jumpToRouteTarget = jumpToRouteTarget,
                            onRouteJumpHandled = { routeJumpHandled = true },
                            currentChatModel = currentChatModel,
                            bigScreen = true,
                            momentsVisible = momentsVisible,
                            onMomentsVisibilityChange = { momentsVisible = it },
                            errors = errors,
                            onDismissError = { vm.dismissError(it) },
                            onClearAllErrors = { vm.clearAllErrors() },
                            heartbeatAnswerId = heartbeatAnswerId.takeUnless { isInitializing },
                            onHeartbeatAnswerHandled = onHeartbeatAnswerHandled,
                        )
                    }
                }

                else -> {
                    ModalNavigationDrawer(
                        drawerState = drawerState,
                        drawerContent = {
                            ChatDrawerContent(
                                navController = navController,
                                current = conversation,
                                vm = vm,
                                settings = setting
                            )
                        }
                    ) {
                        ChatPageContent(
                            chatReady = routeReady && !momentsRoutePending,
                            requireCompressionSetup = requireCompressionSetup,
                            inputState = inputState,
                            loadingJob = loadingJob,
                            processingStatus = processingStatus,
                            setting = setting,
                            conversation = conversation,
                            drawerState = drawerState,
                            navController = navController,
                            vm = vm,
                            chatListState = chatListState,
                            routeTargetNodeId = nodeId,
                            jumpToRouteTarget = jumpToRouteTarget,
                            onRouteJumpHandled = { routeJumpHandled = true },
                            currentChatModel = currentChatModel,
                            bigScreen = false,
                            momentsVisible = momentsVisible,
                            onMomentsVisibilityChange = { momentsVisible = it },
                            errors = errors,
                            onDismissError = { vm.dismissError(it) },
                            onClearAllErrors = { vm.clearAllErrors() },
                            heartbeatAnswerId = heartbeatAnswerId.takeUnless { isInitializing },
                            onHeartbeatAnswerHandled = onHeartbeatAnswerHandled,
                        )
                    }
                    BackHandler(drawerState.isOpen) {
                        scope.launch { drawerState.close() }
                    }
                }
            }

            if (isInitializing && initializationError == null) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent().changes.forEach { it.consume() }
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            } else if (initializationError != null) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent().changes.forEach { it.consume() }
                                }
                            }
                        },
                )
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val initializationErrors = errors.filter { it.conversationId == id }
                    if (initializationErrors.isNotEmpty()) {
                        ErrorCardsDisplay(
                            errors = initializationErrors,
                            onDismissError = vm::dismissError,
                            onClearAllErrors = vm::clearAllErrors,
                        )
                    } else {
                        Text(initializationError.localizedMessage ?: initializationError.toString())
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatPageContent(
    chatReady: Boolean,
    requireCompressionSetup: Boolean,
    inputState: ChatInputState,
    loadingJob: Job?,
    processingStatus: String? = null,
    setting: Settings,
    bigScreen: Boolean,
    conversation: Conversation,
    drawerState: DrawerState,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    routeTargetNodeId: Uuid?,
    jumpToRouteTarget: Boolean,
    onRouteJumpHandled: () -> Unit,
    currentChatModel: Model?,
    momentsVisible: Boolean,
    onMomentsVisibilityChange: (Boolean) -> Unit,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    heartbeatAnswerId: String?,
    onHeartbeatAnswerHandled: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val context = LocalContext.current

    var showCompressDialog by rememberSaveable(conversation.id) { mutableStateOf(false) }
    var compressSuggestedContextTokens by rememberSaveable(conversation.id) { mutableStateOf<Int?>(null) }
    var forceShowManualContextField by rememberSaveable(conversation.id) { mutableStateOf(false) }

    var previewMode by rememberSaveable { mutableStateOf(false) }
    var showCompressedMessages by rememberSaveable(conversation.id) { mutableStateOf(false) }
    val archive = remember(
        conversation.id, conversation.compressedMessageNodeIds, showCompressedMessages,
    ) {
        if (showCompressedMessages && conversation.hasCompressedMessages) {
            ArchivedHistory(conversation, vm::historyNodes)
        } else null
    }
    val displayed by remember(archive, conversation) {
        androidx.compose.runtime.derivedStateOf { archive?.project(conversation) ?: conversation }
    }
    var summaryEditorVisible by rememberSaveable(conversation.id) { mutableStateOf(false) }
    var voiceCallVisible by rememberSaveable(conversation.id) { mutableStateOf(false) }
    var voiceCallHistoryId by rememberSaveable(conversation.id) { mutableStateOf<String?>(null) }
    var awaitInitialVoiceCallReply by rememberSaveable(conversation.id) { mutableStateOf(false) }
    var activeCallId by rememberSaveable(conversation.id) { mutableStateOf(Uuid.random().toString()) }
    var initialVoiceCallToolCallId by rememberSaveable(conversation.id) { mutableStateOf<String?>(null) }
    var handledIncomingVoiceCallId by rememberSaveable(conversation.id) { mutableStateOf<String?>(null) }
    var openMcpTaskId by rememberSaveable(conversation.id) { mutableStateOf<String?>(null) }
    var pendingMcpTaskDeleteId by rememberSaveable(conversation.id) { mutableStateOf<String?>(null) }
    var pendingVoiceCallDeleteId by rememberSaveable(conversation.id) { mutableStateOf<String?>(null) }
    var anonymousQuestionBoxVisible by rememberSaveable(conversation.id) { mutableStateOf(false) }
    var showImmersiveChatTipDialog by remember { mutableStateOf(false) }
    val autoCompression by vm.autoCompressionProgress.collectAsStateWithLifecycle()
    autoCompression?.let { progress ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.auto_compress_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    RabbitLoadingIndicator(Modifier.size(32.dp).align(Alignment.CenterHorizontally))
                    Text(stringResource(
                        if (progress.source == CompressionSource.MID_TURN_AUTO) R.string.auto_compress_tool
                        else R.string.auto_compress_pre
                    ))
                    Text(stringResource(
                        R.string.auto_compress_usage,
                        formatCompressionTokens(progress.estimatedTokens),
                        exactCompressionK(progress.triggerTokens) + "k",
                    ))
                }
            },
            confirmButton = {
                TextButton(onClick = progress::cancel) { Text(stringResource(R.string.auto_compress_cancel)) }
            },
        )
    }
    LaunchedEffect(vm) {
        vm.compressionCompleted.collect { count ->
            android.widget.Toast.makeText(
                context, context.getString(R.string.auto_compress_done, count), android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }
    var compressionMemoryNotice by remember { mutableStateOf<me.rerere.rikkahub.service.CompressionMemoryNotice?>(null) }
    LaunchedEffect(vm, conversation.id) {
        vm.compressionMemoryNoticeFlow.collect { notice ->
            if (notice.conversationId == conversation.id) {
                compressionMemoryNotice = notice
            }
        }
    }
    val assistant = setting.getAssistantById(conversation.assistantId) ?: setting.getCurrentAssistant()
    val widgetProviders: ProviderManager = koinInject()
    val widgetAnswerHandler = remember(setting, assistant, widgetProviders) {
        { question: String -> widgetAnswer(setting, assistant, widgetProviders, question) }
    }
    val incomingVoiceCall = conversation.currentMessages
        .pendingIncomingVoiceCall()
        ?.takeUnless { it.toolCallId == handledIncomingVoiceCallId || it.toolCallId == heartbeatAnswerId }
    val ttsState = LocalTTSState.current
    val ttsProviderReady by ttsState.isProviderReady.collectAsStateWithLifecycle()
    val ttsAvailable by ttsState.isAvailable.collectAsStateWithLifecycle()
    val routedVoiceCall = heartbeatAnswerId?.let { conversation.currentMessages.pendingIncomingVoiceCall(invitationId = it) }
    LaunchedEffect(heartbeatAnswerId, ttsProviderReady, ttsAvailable, routedVoiceCall) {
        val invitationId = heartbeatAnswerId ?: return@LaunchedEffect
        if (!ttsProviderReady) return@LaunchedEffect
        val request = routedVoiceCall ?: return@LaunchedEffect
        val callId = Uuid.random().toString()
        if (!ttsAvailable) {
            toaster.show(VOICE_CALL_UNAVAILABLE_MESSAGE, type = ToastType.Error)
        } else if (!voiceCallVisible && vm.acceptHeartbeatVoiceCall(invitationId, callId)) {
            awaitInitialVoiceCallReply = true
            activeCallId = callId
            voiceCallHistoryId = null
            initialVoiceCallToolCallId = request.toolCallId
            voiceCallVisible = true
        }
        onHeartbeatAnswerHandled(invitationId)
    }
    val momentsEnabled = assistant.momentsEnabled
    val momentScopeId = conversation.momentScopeId(assistant)
    val anonymousQuestionBoxEnabled = assistant.anonymousQuestionBoxEnabled
    // The initial empty session already has the route ID before its messages reach this composition.
    val contentReady = conversation.newConversation || conversation.messageNodes.isNotEmpty()
    if (chatReady && contentReady && !momentsVisible && !anonymousQuestionBoxVisible && !voiceCallVisible) {
        val tracker = koinInject<UnreadConversationTracker>()
        val conversationId = conversation.id
        LifecycleResumeEffect(tracker, conversationId) {
            tracker.onConversationVisible(conversationId)
            onPauseOrDispose { tracker.onConversationHidden(conversationId) }
        }
    }
    val anonymousQuestionScopeId = conversation.personaScopeId(assistant)
    val momentAssistantName = conversation.momentPersonaName(assistant)
    val momentsVM: MomentsVM = koinViewModel()
    val anonymousQuestionBoxVM: AnonymousQuestionBoxVM = koinViewModel()
    val momentsUnread = key(momentScopeId) {
        val latestUnreadAt by remember(momentsVM) {
            momentsVM.observeLatestUnreadAt(momentScopeId)
        }.collectAsStateWithLifecycle(null)
        val displayedThrough = remember(momentsVM) { momentsVM.displayedThrough(momentScopeId) }
        val observedDisplayedAt by displayedThrough.collectAsStateWithLifecycle()
        // Dismissing the overlay can recompose before the latest displayed time reaches the collector.
        val displayedAt = maxOf(observedDisplayedAt, displayedThrough.value)
        momentsEnabled && !momentsVisible && latestUnreadAt?.let { it > displayedAt } == true
    }
    val rawAnonymousQuestionUnread by remember(anonymousQuestionScopeId) {
        anonymousQuestionBoxVM.observeHasUnread(anonymousQuestionScopeId)
    }.collectAsStateWithLifecycle(false)
    val anonymousQuestionUnread = anonymousQuestionBoxEnabled && rawAnonymousQuestionUnread
    val hazeState = rememberHazeState()
    val glassBackdropState = rememberHazeState()
    val pendingImageJump = remember(conversation.id) { mutableStateOf<MessageQuote?>(null) }
    var imagePreview by remember(conversation.id, inputState.isEditing()) { mutableStateOf<ImagePreviewRequest?>(null) }
    var resumed by remember(conversation.id) { mutableStateOf(0) }
    LifecycleResumeEffect(conversation.id) {
        resumed++
        onPauseOrDispose { }
    }
    val imageQuotes = ImageQuoteSession(
        conversation = displayed,
        refresh = vm.imageQuoteRefresh + resumed,
        loadHistory = vm::imageQuoteConversation,
        pendingJump = pendingImageJump,
        enabled = !inputState.isEditing() && chatReady,
        openPreview = { imagePreview = it },
        onSelect = { inputState.chooseChatImage(it) },
        onContinue = { quote, question ->
            val lock = setting.usageReminderState.allLocks()[context.packageName]
            val locked = setting.usageReminderConfig.lockEnabled && lock?.source == "ai_tool" &&
                lock.targetPackageName == context.packageName && lock.lockedUntilMillis > System.currentTimeMillis()
            val canSend = inputState.snapshotDraft() == null && inputState.pendingFileImports == 0 &&
                loadingJob == null && currentChatModel != null && !inputState.isEditing() && !locked
            inputState.chooseChatImage(quote, question)
            // Never include an unrelated draft or its attachments in a one-tap follow-up.
            if (canSend) vm.sendDraft()
            chatListState.requestScrollToItem(Int.MAX_VALUE)
        },
        onReattach = { quote, question ->
            inputState.reattachRequest = ImageReattachment(quote, question)
        },
    )
    imagePreview?.let { request ->
        ImageQuotePreview(request, imageQuotes, onDismiss = { imagePreview = null })
    }

    TTSAutoPlay(
        vm = vm,
        setting = setting,
        conversation = conversation,
        onUpdateTtsMessage = { messageId, transform ->
            vm.updateMessage(messageId, transform)
        },
    )
    LaunchedEffect(momentsEnabled) {
        if (!momentsEnabled) {
            onMomentsVisibilityChange(false)
        }
    }
    LaunchedEffect(anonymousQuestionBoxEnabled) {
        if (!anonymousQuestionBoxEnabled) anonymousQuestionBoxVisible = false
    }

    Surface(
        color = if (LocalLiquidGlass.current.enabled) Color.Transparent else MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxSize()
    ) {
        AssistantBackground(
            setting = setting,
            assistant = assistant,
            modifier = Modifier.hazeSource(hazeState).hazeSource(glassBackdropState),
            dimWallpaperForDarkMode = true,
        )
        CompositionLocalProvider(LocalImageQuoteSession provides imageQuotes) {
        Scaffold(
            topBar = {
                TopBar(
                        settings = setting,
                        onOpenMcpTaskRecord = { openMcpTaskId = it },
                        conversation = conversation,
                        bigScreen = bigScreen,
                        drawerState = drawerState,
                        previewMode = previewMode,
                        showCompressedMessages = showCompressedMessages,
                        onNewChat = {
                            navigateToChatPage(navController)
                        },
                        onClickMenu = {
                            previewMode = !previewMode
                        },
                        onToggleCompressedMessages = {
                            showCompressedMessages = !showCompressedMessages
                        },
                        onToggleThinkingAndToolCards = {
                            vm.toggleAssistantChatThinkingAndToolCards(assistant.id)
                            if (!setting.displaySetting.dismissImmersiveChatTip) {
                                showImmersiveChatTipDialog = true
                            }
                        },
                        cleaningCompressedSummary = vm.cleaningCompressedSummary,
                        onCleanCompressedSummary = vm::cleanCompressedSummary,
                        onCompressedSummaryChange = { newSummary ->
                            if (!vm.cleaningCompressedSummary) vm.updateMetadata { current ->
                                if (newSummary.isNullOrBlank() && current.activeCompressedMessageNodeIds.isNotEmpty()) {
                                    current
                                } else {
                                    current.copy(compressedSummary = newSummary)
                                }
                            }
                        },
                        onSummaryEditorVisibilityChange = {
                            summaryEditorVisible = it
                        },
                        onOpenVoiceCall = {
                            voiceCallHistoryId = null
                            awaitInitialVoiceCallReply = false
                            activeCallId = Uuid.random().toString()
                            initialVoiceCallToolCallId = null
                            voiceCallVisible = true
                        },
                        showMoments = momentsEnabled,
                        momentsUnread = momentsUnread,
                        onOpenMoments = {
                            onMomentsVisibilityChange(true)
                        },
                        showAnonymousQuestionBox = anonymousQuestionBoxEnabled,
                        anonymousQuestionBoxUnread = anonymousQuestionUnread,
                        onOpenAnonymousQuestionBox = { anonymousQuestionBoxVisible = true },
                        onUpdateTitle = {
                            vm.updateTitle(it)
                        }
                    )
            },
            bottomBar = {
                ChatInput(
                    state = inputState,
                    importScope = vm.viewModelScope,
                    loading = loadingJob != null,
                    settings = setting,
                    conversation = conversation,
                    mcpManager = vm.mcpManager,
                    hazeState = if (LocalLiquidGlass.current.enabled) glassBackdropState else hazeState,
                    onCancelClick = {
                        vm.stopGeneration()
                    },
                    enableSearch = setting.enableWebSearch && assistant.webSearchEnabled,
                    onToggleSearch = { enabled ->
                        vm.setAssistantWebSearchEnabled(assistant.id, enabled)
                    },
                    onSendClick = {
                        if (currentChatModel == null) {
                            toaster.show("请先选择模型", type = ToastType.Error)
                            return@ChatInput
                        }
                        if (inputState.isEditing()) {
                            vm.handleMessageEdit(
                                parts = inputState.getContents(),
                                stickers = inputState.pendingStickers,
                                messageId = inputState.editingMessage!!,
                            )
                            inputState.clearInput()
                        } else {
                            vm.sendDraft()
                            scope.launch {
                                chatListState.requestScrollToItem(Int.MAX_VALUE)
                            }
                        }
                    },
                    onLongSendClick = {
                        if (inputState.isEditing()) {
                            vm.handleMessageEdit(
                                parts = inputState.getContents(),
                                stickers = inputState.pendingStickers,
                                messageId = inputState.editingMessage!!,
                            )
                            inputState.clearInput()
                        } else {
                            vm.sendDraft(answer = false)
                            scope.launch {
                                chatListState.requestScrollToItem(Int.MAX_VALUE)
                            }
                        }
                    },
                    onUpdateChatModel = {
                        vm.setChatModel(assistant = setting.getCurrentAssistant(), model = it)
                    },
                    onUpdateAssistant = {
                        vm.updateSettings(
                            setting.copy(
                                assistants = setting.assistants.map { assistant ->
                                    if (assistant.id == it.id) {
                                        it
                                    } else {
                                        assistant
                                    }
                                }
                            )
                        )
                    },
                    onUpdateConversation = { edited ->
                        vm.updateMetadata { latest -> latest.copy(
                            modeInjectionIds = if (edited.modeInjectionIds != conversation.modeInjectionIds) edited.modeInjectionIds else latest.modeInjectionIds,
                            lorebookIds = if (edited.lorebookIds != conversation.lorebookIds) edited.lorebookIds else latest.lorebookIds,
                        ) }
                    },
                    onUpdateSearchService = { index ->
                        vm.updateSettings(
                            setting.copy(
                                searchServiceSelected = index
                            )
                        )
                    },
                    onSaveCompression = { targetKey, config, asDefault, clearRevision, compressNow ->
                        vm.saveCompression(assistant.id, targetKey, config, asDefault, clearRevision, compressNow).also { job ->
                            if (compressNow) scope.launch {
                                job.join()
                                if (!job.isCancelled) {
                                    val editingMessage = inputState.editingMessage
                                    val editingMessageStillVisible = editingMessage != null &&
                                        vm.conversation.value.visibleMessageNodes.any { node ->
                                            node.messages.any { message -> message.id == editingMessage }
                                        }
                                    if (editingMessage != null && !editingMessageStillVisible) {
                                        inputState.clearInput()
                                    } else {
                                        inputState.exitEditingMode()
                                    }
                                }
                            }
                        }
                    },
                    onUndoCompression = {
                        vm.undoLastCompression().also { job ->
                            job.invokeOnCompletion { cause ->
                                if (cause == null) {
                                    scope.launch {
                                        chatListState.requestScrollToItem(Int.MAX_VALUE)
                                    }
                                }
                            }
                        }
                    },
                    compressionBusy = vm.cleaningCompressedSummary,
                    showCompressDialog = showCompressDialog || requireCompressionSetup,
                    requireCompressionSetup = requireCompressionSetup,
                    onShowCompressDialogChange = { showCompressDialog = it },
                    onOpenCompressDialog = {
                        compressSuggestedContextTokens = null
                        forceShowManualContextField = false
                        showCompressDialog = true
                    },
                    compressSuggestedContextTokens = compressSuggestedContextTokens,
                    forceShowManualContextField = forceShowManualContextField,
                )
            },
            containerColor = Color.Transparent,
        ) { innerPadding ->
            CompositionLocalProvider(
                LocalWidgetAnswer provides widgetAnswerHandler.takeIf { LocalToolOption.InteractiveWidget in assistant.localTools },
                LocalInteractiveWidgetEnabled provides (LocalToolOption.InteractiveWidget in assistant.localTools),
                LocalInteractiveWidgetSendPrompt provides { prompt ->
                    if (inputState.fillWidgetDraft(prompt)) {
                        toaster.show("已填入输入框，可修改或点发送")
                    } else {
                        toaster.show("请先完成或取消消息编辑")
                    }
                },
            ) {
            ChatList(
                innerPadding = innerPadding,
                conversation = displayed.forNormalChatDisplay(routeTargetNodeId),
                live = conversation,
                archive = archive,
                historyMatches = vm::historyMatches,
                state = chatListState,
                loading = loadingJob != null,
                processingStatus = processingStatus,
                previewMode = previewMode,
                showCompressedMessages = showCompressedMessages,
                routeJumpNodeId = routeTargetNodeId.takeIf { jumpToRouteTarget },
                onRouteJumpHandled = onRouteJumpHandled,
                externalEditorVisible = summaryEditorVisible,
                onQuote = if (inputState.isEditing()) null else { quote -> inputState.quotedMessage = quote },
                onRevealCompressed = { showCompressedMessages = true },
                settings = setting,
                hazeState = hazeState,
                glassHazeState = glassBackdropState,
                errors = errors,
                onOpenCompressContext = { suggested ->
                    compressSuggestedContextTokens = suggested
                    forceShowManualContextField = true
                    showCompressDialog = true
                },
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRegenerate = {
                    vm.regenerateAtMessage(it)
                },
                onEdit = {
                    inputState.edit(it)
                },
                onForkMessage = {
                    scope.launch {
                        val fork = vm.forkMessage(message = it) ?: return@launch
                        navigateToChatPage(navController, chatId = fork.id)
                    }
                },
                onDelete = {
                    if (loadingJob != null) {
                        vm.showDeleteBlockedWhileGeneratingError()
                    } else {
                        val record = it.voiceCallRecord()
                        val task = it.mcpTaskRecord()
                        when {
                            task != null -> pendingMcpTaskDeleteId = task.taskId
                            record?.standalone == true -> pendingVoiceCallDeleteId = record.callId
                            else -> vm.deleteMessage(it)
                        }
                    }
                },
                onUpdateMessage = { newNode ->
                    vm.updateNode(newNode.id) { latest ->
                        latest.copy(
                            messageNodes = latest.messageNodes.map { node ->
                                if (node.id == newNode.id) node.applyDisplayedUpdate(newNode) else node
                            }
                        )
                    }
                },
                onUpdateTtsMessage = { messageId, transform ->
                    vm.updateMessage(messageId, transform)
                },
                onClickSuggestion = { suggestion ->
                    inputState.exitEditingMode()
                    inputState.setMessageText(suggestion)
                },
                onTranslate = { message, locale ->
                    vm.translateMessage(message, locale)
                },
                onClearTranslation = { message ->
                    vm.clearTranslationField(message.id)
                },
                onTranslateChatVoiceSegment = { message, segmentIndex, sourceText, locale ->
                    vm.translateChatVoiceSegment(message, segmentIndex, sourceText, locale)
                },
                onClearChatVoiceSegmentTranslation = { message, segmentIndex ->
                    vm.clearChatVoiceSegmentTranslation(message.id, segmentIndex)
                },
                onExitPreview = {
                    previewMode = false
                },
                onToolApproval = { toolCallId, approved, reason ->
                    vm.handleToolApproval(toolCallId, approved, reason)
                },
                onToolAnswer = { toolCallId, answer ->
                    vm.handleToolAnswer(toolCallId, answer)
                },
                onToggleFavorite = { node ->
                    vm.toggleMessageFavorite(node) { archive?.favoriteChanged(node.id, it) }
                },
                onOpenMcpTaskRecord = { openMcpTaskId = it },
                onOpenVoiceCallRecord = { callId ->
                    voiceCallHistoryId = callId
                    voiceCallVisible = true
                },
                onConversationSystemPromptChange = { newPrompt ->
                    vm.updateMetadata { it.copy(customSystemPrompt = newPrompt) }
                },
            )
            }
        }
        }
        key(conversation.id, activeCallId, voiceCallHistoryId) {
            VoiceCallOverlay(
                visible = voiceCallVisible,
                historyCallId = voiceCallHistoryId,
                awaitInitialAssistantReply = awaitInitialVoiceCallReply,
                activeCallId = activeCallId,
                initialVoiceCallToolCallId = initialVoiceCallToolCallId,
                conversation = conversation,
                userAvatar = setting.displaySetting.userAvatar,
                userName = setting.displaySetting.userNickname.ifBlank { "我" },
                assistantAvatar = assistant.avatar,
                assistantName = assistant.name.ifBlank { "AI" },
                loadingJob = loadingJob,
                hasChatModel = currentChatModel != null,
                vm = vm,
                onDismiss = {
                    voiceCallVisible = false
                    voiceCallHistoryId = null
                    awaitInitialVoiceCallReply = false
                    vm.releaseVoiceCall(activeCallId)
                    initialVoiceCallToolCallId = null
                },
                onVoiceCallClosed = vm::reportVoiceCallClosed,
                onMessageSubmitted = {
                    scope.launch {
                        chatListState.requestScrollToItem(Int.MAX_VALUE)
                    }
                }
            )
        }
        incomingVoiceCall?.let { request ->
            IncomingVoiceCallOverlay(
                request = request,
                setting = setting,
                assistant = assistant,
                userAvatar = setting.displaySetting.userAvatar,
                userName = setting.displaySetting.userNickname.ifBlank { "我" },
                assistantAvatar = assistant.avatar,
                assistantName = assistant.name.ifBlank { "AI" },
                onAccept = {
                    handledIncomingVoiceCallId = request.toolCallId
                    val callId = Uuid.random().toString()
                    if (vm.acceptForegroundChatVoiceCall(request.toolCallId, callId)) {
                        awaitInitialVoiceCallReply = true
                        activeCallId = callId
                        voiceCallHistoryId = null
                        initialVoiceCallToolCallId = request.toolCallId
                        voiceCallVisible = true
                    }
                },
                onReject = { reason ->
                    handledIncomingVoiceCallId = request.toolCallId
                    vm.handleToolApproval(
                        toolCallId = request.toolCallId,
                        approved = false,
                        reason = reason,
                    )
                },
            )
        }
        compressionMemoryNotice?.let { notice ->
            AlertDialog(
                onDismissRequest = { compressionMemoryNotice = null },
                title = { Text(stringResource(R.string.compression_memory_notice_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.compression_memory_notice_body,
                            notice.longAdded,
                            notice.longUpdated,
                            notice.emergentAdded,
                            notice.emergentUpdated,
                        )
                    )
                },
                confirmButton = {
                    TextButton(onClick = { compressionMemoryNotice = null }) {
                        Text(stringResource(R.string.immersive_chat_tip_confirm))
                    }
                },
            )
        }
        if (showImmersiveChatTipDialog) {
            AlertDialog(
                onDismissRequest = { showImmersiveChatTipDialog = false },
                title = { Text(stringResource(R.string.immersive_chat_tip_title)) },
                text = { Text(stringResource(R.string.immersive_chat_tip_body)) },
                confirmButton = {
                    TextButton(onClick = { showImmersiveChatTipDialog = false }) {
                        Text(stringResource(R.string.immersive_chat_tip_confirm))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            vm.updateSettings(
                                setting.copy(
                                    displaySetting = setting.displaySetting.copy(
                                        dismissImmersiveChatTip = true,
                                    )
                                )
                            )
                            showImmersiveChatTipDialog = false
                        }
                    ) {
                        Text(stringResource(R.string.immersive_chat_tip_dont_remind))
                    }
                },
            )
        }
        MomentsOverlay(
            visible = momentsVisible && momentsEnabled,
            assistantId = momentScopeId,
            assistant = assistant,
            conversation = conversation,
            assistantName = momentAssistantName,
            settings = setting,
            vm = momentsVM,
            onDismiss = {
                onMomentsVisibilityChange(false)
            },
        )
        AnonymousQuestionBoxOverlay(
            visible = anonymousQuestionBoxVisible && anonymousQuestionBoxEnabled,
            scopeId = anonymousQuestionScopeId,
            assistant = assistant,
            conversation = conversation,
            settings = setting,
            conversationSystemPrompt = conversation.customSystemPrompt
                ?.takeIf { assistant.allowConversationSystemPrompt && it.isNotBlank() },
            vm = anonymousQuestionBoxVM,
            onDismiss = { anonymousQuestionBoxVisible = false },
        )
    }
    openMcpTaskId?.let { taskId ->
        val record = conversation.standaloneMcpTaskRecord(taskId) ?: displayed.standaloneMcpTaskRecord(taskId)
        if (record == null) {
            LaunchedEffect(taskId, conversation.hasUnloadedCompressedNodes) {
                // A reply can outlive its ledger in the visible history after compression.
                if (conversation.hasUnloadedCompressedNodes && vm.loadCompressedHistory()) return@LaunchedEffect
                openMcpTaskId = null
                toaster.show(context.getString(R.string.mcp_task_unavailable))
            }
        } else {
            val compressing by vm.compressingMcpTasks.collectAsStateWithLifecycle()
            McpTaskRecordSheet(
                record = record,
                compressing = taskId in compressing,
                onFinish = { vm.finishMcpTaskRecord(taskId) },
                onOrganize = vm::compressMcpTaskRecord,
                onSave = { summary, complete -> vm.updateMcpTaskRecordSummary(taskId, summary, complete) },
                onDismiss = { openMcpTaskId = null },
            )
        }
    }
    RikkaConfirmDialog(
        show = pendingMcpTaskDeleteId != null,
        title = "删除后台任务记录？",
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            if (loadingJob != null) vm.showDeleteBlockedWhileGeneratingError()
            else pendingMcpTaskDeleteId?.let(vm::deleteMcpTaskRecord)
            pendingMcpTaskDeleteId = null
        },
        onDismiss = { pendingMcpTaskDeleteId = null },
        text = { Text("这张卡片里的账单、过程记忆和动作记录将一并删除，无法撤销。") },
    )
    RikkaConfirmDialog(
        show = pendingVoiceCallDeleteId != null,
        title = "是否删除",
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            pendingVoiceCallDeleteId?.let(vm::deleteVoiceCallRecord)
            pendingVoiceCallDeleteId = null
        },
        onDismiss = { pendingVoiceCallDeleteId = null },
        text = { Text("删除后将同时删除这次通话的原始对话和音频，无法撤销。") },
    )
}

@Composable
private fun McpTaskStatus(tasks: List<McpTaskRecord>, onOpen: (String) -> Unit) {
    if (tasks.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    val pulse = rememberInfiniteTransition(label = "task status").animateFloat(
        initialValue = 0.52f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(950), RepeatMode.Reverse),
        label = "running",
    )
    val colors = MaterialTheme.colorScheme
    val green = if (colors.surface.luminance() > 0.5f) Color(0xFF146735) else Color(0xFF92E8A3)
    val description = stringResource(R.string.mcp_task_running, tasks.size)
    Box {
        Surface(
            onClick = { if (tasks.size == 1) onOpen(tasks.single().taskId) else expanded = true },
            shape = CircleShape,
            color = green.copy(alpha = 0.12f),
            modifier = Modifier.semantics { contentDescription = description },
        ) {
            Row(
                Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).graphicsLayer { alpha = pulse.value }.background(green, CircleShape))
                Text(stringResource(R.string.mcp_task_count, tasks.size), style = MaterialTheme.typography.labelMedium,
                    maxLines = 1, color = colors.onSurface)
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            tasks.forEach { task ->
                DropdownMenuItem(
                    text = { Text(task.mcpTaskTitle(), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    onClick = {
                        expanded = false
                        onOpen(task.taskId)
                    },
                )
            }
        }
    }
}

@Composable
private fun TopBar(
    settings: Settings,
    onOpenMcpTaskRecord: (String) -> Unit,
    conversation: Conversation,
    drawerState: DrawerState,
    bigScreen: Boolean,
    previewMode: Boolean,
    showCompressedMessages: Boolean,
    onClickMenu: () -> Unit,
    onToggleCompressedMessages: () -> Unit,
    onToggleThinkingAndToolCards: () -> Unit,
    onCompressedSummaryChange: (String?) -> Unit,
    cleaningCompressedSummary: Boolean,
    onCleanCompressedSummary: ((Result<String>) -> Unit) -> Unit,
    onSummaryEditorVisibilityChange: (Boolean) -> Unit,
    onOpenVoiceCall: () -> Unit,
    showMoments: Boolean,
    momentsUnread: Boolean,
    onOpenMoments: () -> Unit,
    showAnonymousQuestionBox: Boolean,
    anonymousQuestionBoxUnread: Boolean,
    onOpenAnonymousQuestionBox: () -> Unit,
    onNewChat: () -> Unit,
    onUpdateTitle: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val titleState = useEditState<String> {
        onUpdateTitle(it)
    }
    val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
    val actionItems = buildList<@Composable () -> Unit> {
        add {
            IconButton(
                onClick = onOpenVoiceCall
            ) {
                Icon(HugeIcons.Voice, "Voice call")
            }
        }
        assistant?.let { currentAssistant ->
            val hidden = currentAssistant.hideChatThinkingAndToolCards
            add {
                IconButton(onClick = onToggleThinkingAndToolCards) {
                    Icon(
                        imageVector = if (hidden) HugeIcons.ArrowDownDouble else HugeIcons.ArrowUpDouble,
                        contentDescription = stringResource(
                            if (hidden) R.string.chat_show_tool_thinking_cards
                            else R.string.chat_hide_tool_thinking_cards,
                        ),
                    )
                }
            }
        }
        if (showMoments) {
            add {
                MomentsButton(
                    hasUnread = momentsUnread,
                    onClick = onOpenMoments,
                )
            }
        }
        if (showAnonymousQuestionBox) {
            add {
                AnonymousQuestionBoxButton(
                    hasUnread = anonymousQuestionBoxUnread,
                    onClick = onOpenAnonymousQuestionBox,
                )
            }
        }

        if (
            conversation.hasCompressedMessages ||
            conversation.compressedMessageNodeIds.isNotEmpty() ||
            conversation.compressedSummary?.isNotBlank() == true
        ) {
            add {
                IconButton(
                    onClick = onToggleCompressedMessages
                ) {
                    Icon(
                        imageVector = if (showCompressedMessages) HugeIcons.View else HugeIcons.ViewOff,
                        contentDescription = if (showCompressedMessages) {
                            "Hide compressed messages"
                        } else {
                            "Show compressed messages"
                        }
                    )
                }
            }
        }

        conversation.compressedSummary?.takeIf { it.isNotBlank() }?.let { summary ->
            val autoCompressConfig = settings.getAssistantById(conversation.assistantId)
                ?.compressionFor(conversation)
            add {
                key(conversation.id) {
                    ConversationSummaryButton(
                        summary = summary,
                        autoCompressEnabled = autoCompressConfig?.enabled == true,
                        onSummaryChange = onCompressedSummaryChange,
                        onEditorVisibilityChange = onSummaryEditorVisibilityChange,
                        allowClear = conversation.activeCompressedMessageNodeIds.isEmpty(),
                        cleaning = cleaningCompressedSummary,
                        onCleanSummary = onCleanCompressedSummary,
                    )
                }
            }
        }

        add {
            IconButton(
                onClick = onClickMenu
            ) {
                Icon(if (previewMode) HugeIcons.Cancel01 else HugeIcons.LeftToRightListBullet, "Chat Options")
            }
        }
        add {
            IconButton(
                onClick = onNewChat
            ) {
                Icon(HugeIcons.MessageAdd01, "New Message")
            }
        }
    }
    val actionPages = actionItems.chunked(3)
    val pagerState = rememberPagerState { actionPages.size }

    LaunchedEffect(actionPages.size) {
        if (actionPages.isNotEmpty() && pagerState.currentPage >= actionPages.size) {
            pagerState.scrollToPage(actionPages.lastIndex)
        }
    }

    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        navigationIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!bigScreen) {
                    IconButton(
                        onClick = {
                            scope.launch { drawerState.open() }
                        }
                    ) {
                        val tracker = koinInject<UnreadConversationTracker>()
                        val unreadIds by tracker.unreadConversationIds.collectAsStateWithLifecycle()
                        Box {
                            Icon(HugeIcons.Menu03, "Messages")
                            if (unreadIds.any { it != conversation.id }) {
                                UnreadConversationDot(Modifier.align(Alignment.TopEnd).offset(x = 3.dp, y = (-3).dp))
                            }
                        }
                    }
                }
            }
        },
        title = {
            val editTitleWarning = stringResource(R.string.chat_page_edit_title_warning)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    modifier = Modifier.weight(1f, fill = false),
                    onClick = {
                        if (conversation.messageNodes.isNotEmpty()) {
                            titleState.open(conversation.title)
                        } else {
                            toaster.show(editTitleWarning, type = ToastType.Warning)
                        }
                    },
                    color = Color.Transparent,
                ) {
                    Column {
                        val assistant = settings.getCurrentAssistant()
                        val model = settings.getCurrentChatModel()
                        val provider = model?.findProvider(providers = settings.providers, checkOverwrite = false)
                        Text(
                            text = conversation.title.ifBlank { stringResource(R.string.chat_page_new_chat) },
                            maxLines = 1,
                            style = MaterialTheme.typography.bodyMedium,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (model != null && provider != null) {
                            Text(
                                text = "${assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }} / ${model.displayName} (${provider.name})",
                                overflow = TextOverflow.Ellipsis,
                                maxLines = 1,
                                color = LocalContentColor.current.copy(0.65f),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 8.sp,
                                )
                            )
                        }
                    }
                }
                key(conversation.id) {
                    val tasks = remember(conversation.messageNodes) { conversation.activeMcpTaskRecords() }
                    McpTaskStatus(tasks, onOpenMcpTaskRecord)
                }
            }
        },
        actions = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .width(144.dp)
                        .height(48.dp),
                ) { page ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        actionPages.getOrNull(page)?.forEach { action ->
                            action()
                        }
                    }
                }

                if (actionPages.size > 1) {
                    Row(
                        modifier = Modifier.height(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        repeat(actionPages.size) { page ->
                            Box(
                                modifier = Modifier
                                    .size(if (page == pagerState.currentPage) 6.dp else 4.dp)
                                    .background(
                                        color = if (page == pagerState.currentPage) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                                        },
                                        shape = CircleShape,
                                    )
                            )
                        }
                    }
                }
            }
        },
    )
    titleState.EditStateContent { title, onUpdate ->
        AlertDialog(
            onDismissRequest = {
                titleState.dismiss()
            },
            modifier = Modifier.inputDialogInsets(),
            properties = InputDialogProperties,
            title = {
                Text(stringResource(R.string.chat_page_edit_title))
            },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = onUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        titleState.confirm()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        titleState.dismiss()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }
}
