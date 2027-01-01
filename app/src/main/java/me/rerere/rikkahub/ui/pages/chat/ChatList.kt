package me.rerere.rikkahub.ui.pages.chat

import android.util.Log
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ArrowDownDouble
import me.rerere.hugeicons.stroke.ArrowUpDouble
import me.rerere.hugeicons.stroke.CursorPointer01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Cancel01
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import android.widget.Toast
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalContext
import me.rerere.ai.ui.MessageQuote
import me.rerere.rikkahub.data.model.resolveChatImage
import me.rerere.rikkahub.ui.components.message.LocalImageQuoteRow
import me.rerere.rikkahub.ui.components.message.LocalImageQuoteSession
import me.rerere.rikkahub.ui.components.message.imageQuoteRow
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.replaceRegexes
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceAtLeast
import androidx.compose.ui.zIndex
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.data.mcp.mcpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskReplySource
import me.rerere.rikkahub.ui.components.message.mcpTaskTitle
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.message.McpReplyBubble
import androidx.compose.ui.draw.clipToBounds
import me.rerere.rikkahub.ui.theme.LocalLiquidGlass
import me.rerere.rikkahub.ui.theme.LocalLiquidGlassHaze
import me.rerere.rikkahub.ui.components.richtext.LocalMarkdownSearchTarget
import me.rerere.rikkahub.ui.components.richtext.MarkdownSearchTarget
import me.rerere.rikkahub.ui.components.ui.ErrorCardsDisplay
import me.rerere.rikkahub.ui.components.ui.ListSelectableItem
import me.rerere.rikkahub.ui.components.ui.RabbitLoadingIndicator
import me.rerere.rikkahub.ui.components.ui.Tooltip
import me.rerere.rikkahub.ui.hooks.ImeLazyListAutoScroller
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.rikkahub.utils.plus
import kotlin.uuid.Uuid

private const val TAG = "ChatList"
private const val HISTORY_SEARCH_TAG = "HistorySearch"
private const val LoadingIndicatorKey = "LoadingIndicator"
private const val ScrollBottomKey = "ScrollBottomKey"

// Only the final spacer proves the visible item belongs to the end of the grouped list.
internal fun isChatTailVisible(
    lastKey: Any?,
    lastBottom: Int,
    viewportEnd: Int,
    obscuredHeight: Int,
): Boolean = lastKey == ScrollBottomKey && lastBottom <= viewportEnd - obscuredHeight

@OptIn(ExperimentalFoundationApi::class)
private object SearchTargetBringIntoViewSpec : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
        offset + size / 2f - containerSize / 2f
}

private data class HistoryJump(val id: Uuid, val source: MessageQuote? = null)

private data class ActiveMessageSearch(
    val nodeId: Uuid,
    val markdownTarget: MarkdownSearchTarget,
)

internal fun List<MessageNode>.chatTaskRows(selecting: Boolean = false, targetId: Uuid? = null): List<MessageNode> =
    projectTaskRows(selecting, targetId, emptySet()).nodes

internal data class ChatTaskRows(val nodes: List<MessageNode>, val gapsBefore: Set<Uuid>)

internal fun List<MessageNode>.projectTaskRows(
    selecting: Boolean,
    targetId: Uuid?,
    gapsBefore: Set<Uuid>,
): ChatTaskRows {
    if (selecting) return ChatTaskRows(this, gapsBefore)
    val visibleGaps = mutableSetOf<Uuid>()
    var pendingGap = false
    val rows = filter { node ->
        // The first node after an archived exchange may itself be a hidden, active ledger.
        if (node.id in gapsBefore) pendingGap = true
        val show = node.id == targetId || node.currentMessage.mcpTaskRecord()?.active != true
        if (show && pendingGap) {
            visibleGaps.add(node.id)
            pendingGap = false
        }
        show
    }
    return ChatTaskRows(rows, visibleGaps)
}

@Composable
internal fun ChatList(
    innerPadding: PaddingValues,
    conversation: Conversation,
    live: Conversation = conversation,
    archive: ArchivedHistory? = null,
    historyMatches: suspend (String) -> List<HistoryPreview> = { emptyList() },
    state: LazyListState,
    loading: Boolean,
    processingStatus: String? = null,
    previewMode: Boolean,
    showCompressedMessages: Boolean,
    externalEditorVisible: Boolean = false,
    onQuote: ((MessageQuote) -> Unit)? = null,
    onRevealCompressed: () -> Unit = {},
    settings: Settings,
    hazeState: HazeState,
    glassHazeState: HazeState = hazeState,
    errors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit = {},
    onClearAllErrors: () -> Unit = {},
    onOpenCompressContext: ((Int?) -> Unit)? = null,
    onRegenerate: (UIMessage) -> Unit = {},
    onEdit: (UIMessage) -> Unit = {},
    onForkMessage: (UIMessage) -> Unit = {},
    onDelete: (UIMessage) -> Unit = {},
    onUpdateMessage: (MessageNode) -> Unit = {},
    onUpdateTtsMessage: (messageId: Uuid, transform: (UIMessage) -> UIMessage) -> Unit = { _, _ -> },
    onClickSuggestion: (String) -> Unit = {},
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onTranslateChatVoiceSegment: ((UIMessage, Int, String, java.util.Locale) -> Unit)? = null,
    onClearChatVoiceSegmentTranslation: ((UIMessage, Int) -> Unit)? = null,
    onExitPreview: () -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onOpenVoiceCallRecord: ((String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    routeJumpNodeId: Uuid? = null,
    onRouteJumpHandled: () -> Unit = {},
    onOpenMcpTaskRecord: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    var pendingJumpNodeId by remember(conversation.id) { mutableStateOf<Uuid?>(null) }
    var activeMessageSearch by remember(conversation.id) { mutableStateOf<ActiveMessageSearch?>(null) }
    var highlightedNodeId by remember(conversation.id) { mutableStateOf<Uuid?>(null) }
    val imageSession = LocalImageQuoteSession.current
    val imageJump = imageSession?.pendingJump?.value
    var locatingImage by remember(conversation.id) { mutableStateOf<MessageQuote?>(null) }
    var requested by remember(conversation.id) { mutableStateOf<HistoryJump?>(null) }
    fun jumpTo(id: Uuid, source: MessageQuote? = null) {
        keyboard?.hide()
        pendingJumpNodeId = null
        highlightedNodeId = null
        locatingImage = null
        activeMessageSearch = null
        if (id in live.compressionContextNodeIds) onRevealCompressed()
        requested = HistoryJump(id, source)
    }

    LaunchedEffect(previewMode) {
        if (previewMode) {
            pendingJumpNodeId = null
            activeMessageSearch = null
            requested = null
        }
    }
    LaunchedEffect(imageJump) {
        val quote = imageJump ?: return@LaunchedEffect
        val target = quote.sourceNodeId
        if (target != null) jumpTo(target, quote)
        else Toast.makeText(context, R.string.quote_unavailable, Toast.LENGTH_SHORT).show()
        imageSession?.pendingJump?.value = null
    }
    LaunchedEffect(routeJumpNodeId, previewMode) {
        val nodeId = routeJumpNodeId ?: return@LaunchedEffect
        if (previewMode) onExitPreview() else jumpTo(nodeId)
    }
    val jump = requested
    LaunchedEffect(archive, jump, showCompressedMessages, previewMode, routeJumpNodeId) {
        if (jump == null) {
            if (archive?.empty == true && routeJumpNodeId == null && !previewMode) archive.load(live)
            return@LaunchedEffect
        }
        if (jump.id in live.compressionContextNodeIds) {
            if (!showCompressedMessages) {
                requested = null
                if (jump.id == routeJumpNodeId) onRouteJumpHandled()
                return@LaunchedEffect
            }
            if (archive != null && conversation.needsHistoryForRoute(jump.id)) archive.load(live, jump.id)
        }
        val quote = jump.source
        if (quote != null) {
            val shown = archive?.project(live) ?: live
            val source = shown.messageNodes.firstOrNull { it.id == jump.id }
            if (source == null || quote.sourceConversationId != shown.id ||
                source.currentMessage.id != quote.sourceMessageId ||
                (quote.image != null && shown.resolveChatImage(quote) == null)
            ) {
                Toast.makeText(context, R.string.quote_unavailable, Toast.LENGTH_SHORT).show()
                requested = null
                return@LaunchedEffect
            }
            if (quote.image != null) locatingImage = quote
            if (source.currentMessage.mcpTaskReplySource() != null) highlightedNodeId = source.id
        }
        pendingJumpNodeId = jump.id
        requested = null
    }
    LaunchedEffect(highlightedNodeId) {
        if (highlightedNodeId != null) {
            delay(2400)
            highlightedNodeId = null
            locatingImage = null
        }
    }

    AnimatedContent(
        targetState = previewMode,
        label = "ChatListMode",
        transitionSpec = {
            (fadeIn() + scaleIn(initialScale = 0.8f) togetherWith fadeOut() + scaleOut(targetScale = 0.8f))
        }
    ) { target ->
        if (target) {
            ChatListPreview(
                innerPadding = innerPadding,
                conversation = conversation,
                live = live,
                archive = archive.takeIf { previewMode && requested == null },
                historyMatches = historyMatches,
                showCompressedMessages = showCompressedMessages,
                settings = settings,
                hazeState = hazeState,
                onJumpToMessage = { nodeId, searchQuery ->
                    Log.i(HISTORY_SEARCH_TAG, "select node=$nodeId queryLength=${searchQuery.length} showCompressed=$showCompressedMessages")
                    jumpTo(nodeId)
                    activeMessageSearch = searchQuery.takeIf { it.isNotBlank() }?.let {
                        ActiveMessageSearch(nodeId, MarkdownSearchTarget(it))
                    }
                    onExitPreview()
                },
                animatedVisibilityScope = this@AnimatedContent,
            )
        } else {
            ChatListNormal(
                innerPadding = innerPadding,
                conversation = conversation,
                state = state,
                loading = loading,
                processingStatus = processingStatus,
                showCompressedMessages = showCompressedMessages,
                pendingJumpNodeId = pendingJumpNodeId,
                live = live,
                archive = archive.takeIf { requested == null && !previewMode && routeJumpNodeId == null },
                routeJumpNodeId = routeJumpNodeId,
                highlightedNodeId = highlightedNodeId,
                highlightedImage = locatingImage?.takeIf { it.sourceNodeId == highlightedNodeId },
                activeMessageSearch = activeMessageSearch,
                onJumpHandled = { nodeId, found ->
                    if (pendingJumpNodeId == nodeId) pendingJumpNodeId = null
                    if (locatingImage?.sourceNodeId == nodeId) {
                        if (found == true) highlightedNodeId = nodeId else locatingImage = null
                    }
                    if (routeJumpNodeId == nodeId) {
                        when (found) {
                            true -> highlightedNodeId = nodeId
                            false -> Toast.makeText(context, R.string.favorite_page_source_unavailable, Toast.LENGTH_SHORT).show()
                            null -> Unit
                        }
                        onRouteJumpHandled()
                    }
                },
                externalEditorVisible = externalEditorVisible,
                settings = settings,
                hazeState = hazeState,
                glassHazeState = glassHazeState,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onOpenCompressContext = onOpenCompressContext,
                onRegenerate = onRegenerate,
                onEdit = onEdit,
                onQuote = onQuote,
                onLocateQuote = { quote ->
                    val source = quote.sourceNodeId
                    if (source != null && quote.sourceConversationId == conversation.id) jumpTo(source, quote)
                    else Toast.makeText(context, R.string.quote_unavailable, Toast.LENGTH_SHORT).show()
                },
                onForkMessage = onForkMessage,
                onDelete = onDelete,
                onUpdateMessage = onUpdateMessage,
                onUpdateTtsMessage = onUpdateTtsMessage,
                onClickSuggestion = onClickSuggestion,
                onTranslate = onTranslate,
                onClearTranslation = onClearTranslation,
                onTranslateChatVoiceSegment = onTranslateChatVoiceSegment,
                onClearChatVoiceSegmentTranslation = onClearChatVoiceSegmentTranslation,
                animatedVisibilityScope = this@AnimatedContent,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onOpenVoiceCallRecord = onOpenVoiceCallRecord,
                onOpenMcpTaskRecord = onOpenMcpTaskRecord,
                onToggleFavorite = onToggleFavorite,
                onConversationSystemPromptChange = onConversationSystemPromptChange,
            )
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun ChatListNormal(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    loading: Boolean,
    processingStatus: String? = null,
    showCompressedMessages: Boolean,
    pendingJumpNodeId: Uuid?,
    live: Conversation,
    archive: ArchivedHistory?,
    routeJumpNodeId: Uuid?,
    highlightedNodeId: Uuid?,
    highlightedImage: MessageQuote?,
    activeMessageSearch: ActiveMessageSearch?,
    onJumpHandled: (Uuid, Boolean?) -> Unit,
    externalEditorVisible: Boolean,
    settings: Settings,
    hazeState: HazeState,
    glassHazeState: HazeState,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onOpenCompressContext: ((Int?) -> Unit)?,
    onRegenerate: (UIMessage) -> Unit,
    onEdit: (UIMessage) -> Unit,
    onQuote: ((MessageQuote) -> Unit)?,
    onLocateQuote: (MessageQuote) -> Unit,
    onForkMessage: (UIMessage) -> Unit,
    onDelete: (UIMessage) -> Unit,
    onUpdateMessage: (MessageNode) -> Unit,
    onUpdateTtsMessage: (messageId: Uuid, transform: (UIMessage) -> UIMessage) -> Unit,
    onClickSuggestion: (String) -> Unit,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)?,
    onClearTranslation: (UIMessage) -> Unit,
    onTranslateChatVoiceSegment: ((UIMessage, Int, String, java.util.Locale) -> Unit)?,
    onClearChatVoiceSegmentTranslation: ((UIMessage, Int) -> Unit)?,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onOpenVoiceCallRecord: ((String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    onOpenMcpTaskRecord: ((String) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val liquidGlass = LocalLiquidGlass.current.enabled
    val loadingState by rememberUpdatedState(loading)
    var isRecentScroll by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val activity = LocalContext.current as? me.rerere.rikkahub.RouteActivity

    DisposableEffect(
        activity, state, settings.displaySetting.enableVolumeKeyScroll,
        settings.displaySetting.volumeKeyScrollRatio, liquidGlass, density, innerPadding,
    ) {
        val listener: (Boolean) -> Boolean = { isVolumeUp ->
            if (settings.displaySetting.enableVolumeKeyScroll) {
                val bottomPaddingPx = with(density) {
                    (32.dp + if (liquidGlass) 0.dp else innerPadding.calculateBottomPadding()).toPx()
                }
                val scrollAmount = (state.layoutInfo.viewportSize.height - bottomPaddingPx) *
                    settings.displaySetting.volumeKeyScrollRatio
                scope.launch { state.scrollBy(if (isVolumeUp) -scrollAmount else scrollAmount) }
                true
            } else false
        }
        activity?.volumeKeyListeners?.add(listener)
        onDispose {
            activity?.volumeKeyListeners?.remove(listener)
        }
    }

    val tailVisible by remember(state, density, liquidGlass, innerPadding) {
        derivedStateOf {
            val layout = state.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()
            last != null && isChatTailVisible(
                lastKey = last.key,
                lastBottom = last.offset + last.size,
                viewportEnd = layout.viewportEndOffset,
                obscuredHeight = if (liquidGlass) 0 else with(density) {
                    innerPadding.calculateBottomPadding().roundToPx()
                },
            )
        }
    }

    // 聊天选择
    val selectedItems = remember { mutableStateListOf<Uuid>() }
    var selecting by remember { mutableStateOf(false) }
    var showExportSheet by remember { mutableStateOf(false) }
    var systemPromptEditorVisible by remember { mutableStateOf(false) }

    // 自动跟随键盘滚动
    ImeLazyListAutoScroller(
        lazyListState = state,
        enabled = tailVisible && !systemPromptEditorVisible && !externalEditorVisible && pendingJumpNodeId == null,
    )

    // 对话大小警告对话框
    val sizeInfo = rememberConversationSizeInfo(conversation)
    var showSizeWarningDialog by rememberSaveable(conversation.id) { mutableStateOf(true) }
    if (sizeInfo.showWarning && showSizeWarningDialog) {
        ConversationSizeWarningDialog(
            sizeInfo = sizeInfo,
            onDismiss = { showSizeWarningDialog = false }
        )
    }

    val assistant = remember(settings.assistants, conversation.assistantId) {
        settings.getAssistantById(conversation.assistantId)
    }
    val imessageStyle = assistant?.imessageChatStyle == true
    val modelById = remember(settings.providers) {
        settings.providers
            .flatMap { it.models }
            .associateBy { it.id }
    }
    val history = if (showCompressedMessages) conversation.messageNodes else conversation.visibleMessageNodes
    val targetId = pendingJumpNodeId ?: routeJumpNodeId ?: highlightedNodeId
    val historyGaps = remember(
        conversation.messageNodes, conversation.compressedMessageNodeIds, conversation.unloadedGapsBefore,
        conversation.hasUnloadedCompressedNodes, showCompressedMessages,
    ) { conversation.historyGaps(showCompressedMessages) }
    val (displayedMessageNodes, gapsBefore) = remember(history, selecting, targetId, historyGaps) {
        history.projectTaskRows(selecting, targetId, historyGaps)
    }
    val displayItems = remember(displayedMessageNodes, selecting, gapsBefore) {
        displayedMessageNodes.groupAssistantToolContinuations(groupPolling = !selecting, gapsBefore = gapsBefore)
    }
    val latestRows by rememberUpdatedState(displayItems)
    val latestLive by rememberUpdatedState(live)
    LaunchedEffect(archive, state, pendingJumpNodeId, selecting) {
        if (archive == null || pendingJumpNodeId != null || selecting) return@LaunchedEffect
        snapshotFlow {
            val visible = state.layoutInfo.visibleItemsInfo
            if (visible.isEmpty() || archive.empty) return@snapshotFlow null
            val keys = visible.mapNotNull { it.key as? Uuid }
            val nearby = latestRows.nearVisibleRows(keys) { it.node.id }
            archive.boundary(nearby.flatMap { row -> row.sourceNodes.map { it.id } })
        }.collect { edge ->
            if (edge != null) archive.load(latestLive, edge.anchor, edge.direction)
        }
    }
    val lastMessageNodeId = displayedMessageNodes.lastOrNull { it.currentMessage.mcpTaskRecord() == null }?.id

    val jumpIndex = pendingJumpNodeId?.let(displayItems::indexOfChatNode) ?: -1
    val jumpRowId = displayItems.getOrNull(jumpIndex)?.node?.id
    val keepJumpPosition by rememberUpdatedState(
        routeJumpNodeId != null || pendingJumpNodeId != null || highlightedNodeId != null,
    )
    // Streaming can change the row contents while the target remains at the same position.
    LaunchedEffect(pendingJumpNodeId, jumpIndex, jumpRowId) {
        val nodeId = pendingJumpNodeId ?: return@LaunchedEffect
        val searchTarget = activeMessageSearch?.takeIf { it.nodeId == nodeId }?.markdownTarget
        try {
            Log.d(HISTORY_SEARCH_TAG, "jump start node=$nodeId index=$jumpIndex count=${displayItems.size} queryLength=${searchTarget?.query?.length ?: 0}")
            if (jumpIndex >= 0) {
                snapshotFlow { imeInsets.getBottom(density) }.first { it == 0 }
                if (nodeId == routeJumpNodeId) {
                    state.scrollToItem(jumpIndex)
                } else {
                    state.animateScrollToItem(jumpIndex)
                }
                Log.d(HISTORY_SEARCH_TAG, "message scroll complete node=$nodeId first=${state.firstVisibleItemIndex} offset=${state.firstVisibleItemScrollOffset}")
                searchTarget?.allowBringIntoView()
                Log.d(HISTORY_SEARCH_TAG, "text target enabled node=$nodeId enabled=${searchTarget?.canBringIntoView == true}")
            } else {
                Log.w(HISTORY_SEARCH_TAG, "jump target missing node=$nodeId showCompressed=$showCompressedMessages")
            }
            onJumpHandled(nodeId, jumpIndex >= 0)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (currentCoroutineContext().isActive) onJumpHandled(nodeId, null)
            throw cancelled
        }
    }

    Box(
        modifier = Modifier.fillMaxSize(),
    ) {
        // 自动滚动到底部
        if (settings.displaySetting.enableAutoScroll && pendingJumpNodeId == null && !selecting) {
            LaunchedEffect(state, conversation.id, density, liquidGlass, innerPadding) {
                snapshotFlow {
                    !keepJumpPosition && loadingState && !state.isScrollInProgress && tailVisible && state.canScrollForward
                }.collect { follow ->
                    if (follow) state.requestScrollToItem(state.layoutInfo.totalItemsCount - 1)
                }
            }
        }

        // 判断最近是否滚动
        LaunchedEffect(state.isScrollInProgress) {
            if (state.isScrollInProgress) {
                isRecentScroll = true
                delay(1500)
                isRecentScroll = false
            } else {
                delay(1500)
                isRecentScroll = false
            }
        }

        ChatFontProvider(displaySetting = settings.displaySetting) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    // Reserve the composer area physically; transparent glass must never reveal messages.
                    .padding(
                        top = innerPadding.calculateTopPadding(),
                        bottom = if (liquidGlass) innerPadding.calculateBottomPadding() else 0.dp,
                    )
                    .then(if (liquidGlass) Modifier.clipToBounds() else Modifier),
            ) {
                val bringIntoViewSpec = if (activeMessageSearch != null) {
                    SearchTargetBringIntoViewSpec
                } else {
                    LocalBringIntoViewSpec.current
                }
                CompositionLocalProvider(LocalBringIntoViewSpec provides bringIntoViewSpec) {
                LazyColumn(
                    state = state,
                    contentPadding = PaddingValues(16.dp) + PaddingValues(bottom = 32.dp + if (liquidGlass) 0.dp else innerPadding.calculateBottomPadding()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(if (imessageStyle) 18.dp else 12.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .hazeSource(state = hazeState),
                ) {

            itemsIndexed(
                items = displayItems,
                key = { _, item -> item.node.id },
            ) { index, displayItem ->
                val node = displayItem.node
                Column {
                    if (imessageStyle) {
                        val currentTime = displayItem.sourceNodes.first().currentMessage.createdAt
                        val previousTime = displayItems.getOrNull(index - 1)?.sourceNodes?.last()?.currentMessage?.createdAt
                        if (shouldShowImessageTimeDivider(previousTime, currentTime)) {
                            ChatTimeDivider(formatImessageTimeDivider(currentTime, Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())))
                        }
                    }
                    ListSelectableItem(
                        key = node.id,
                        modifier = if (highlightedNodeId != null && highlightedImage == null &&
                            displayItem.sourceNodes.any { it.id == highlightedNodeId }
                        ) {
                            val shape = MaterialTheme.shapes.medium
                            Modifier
                                .background(MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.72f), shape)
                                .border(2.dp, MaterialTheme.colorScheme.tertiary, shape)
                        } else Modifier,
                        onSelectChange = {
                            val sourceIds = displayItem.sourceNodes.mapTo(mutableSetOf()) { it.id }
                            if (sourceIds.all { it in selectedItems }) {
                                selectedItems.removeAll(sourceIds)
                            } else {
                                selectedItems.addAll(sourceIds)
                            }
                        },
                        selectedKeys = selectedItems,
                        enabled = selecting,
                    ) {
                        val images = remember(displayItem.sourceNodes, highlightedImage, selecting, onQuote == null) {
                            imageQuoteRow(conversation, displayItem.sourceNodes, highlightedImage, !selecting && onQuote != null)
                        }
                        CompositionLocalProvider(
                            LocalImageQuoteRow provides images,
                            LocalMarkdownSearchTarget provides activeMessageSearch
                                ?.takeIf { target -> displayItem.sourceNodes.any { it.id == target.nodeId } }
                                ?.markdownTarget,
                            LocalLiquidGlassHaze provides glassHazeState,
                        ) {
                            val renderMessage: @Composable (ChatMessageDisplayItem, () -> Unit) -> Unit = { row, close ->
                                val source = row.node
                                val archived = row.sourceNodes.any { it.id in conversation.compressedMessageNodeIds }
                                ChatMessage(
                                    node = source,
                                    onLocateQuote = onLocateQuote,
                                    onQuote = onQuote?.takeUnless { selecting }?.let { submit ->
                                        { segment ->
                                            row.buildQuote(conversation, segment) { text ->
                                                if (source.role == me.rerere.ai.core.MessageRole.USER) {
                                                    text.replaceRegexes(assistant, AssistantAffectScope.USER, visual = true)
                                                } else {
                                                    text.replaceRegexes(
                                                        assistant, AssistantAffectScope.ASSISTANT,
                                                        visual = true, lorebooks = settings.lorebooks,
                                                    )
                                                }
                                            }?.let { close(); submit(it) }
                                        }
                                    },
                                    model = source.currentMessage.modelId?.let(modelById::get),
                                    assistant = assistant,
                                    hideThinkingAndToolCardsInChat = assistant?.hideChatThinkingAndToolCards == true,
                                    loading = loading && row.sourceNodes.any { it.id == lastMessageNodeId },
                                    allowActions = row.showActions,
                                    showGenerationSpeed = row.showGenerationSpeed,
                                    onRegenerate = if (archived) null else ({
                                        onRegenerate(row.sourceNodes.first().currentMessage)
                                    }),
                                    onEdit = {
                                        close()
                                        onEdit(row.sourceNodes.last().currentMessage)
                                    },
                                    onFork = if (archived) null else ({
                                        close()
                                        onForkMessage(row.sourceNodes.last().currentMessage)
                                    }),
                                    onDelete = {
                                        close()
                                        row.sourceNodes.forEach { onDelete(it.currentMessage) }
                                    },
                                    onShare = {
                                        selecting = true  // 使用 CoroutineScope 延迟状态更新
                                        selectedItems.clear()
                                        selectedItems.addAll(
                                            displayItems.take(index + 1).flatMap { it.sourceNodes }
                                                .takeWhile { it.id != row.sourceNodes.last().id }
                                                .map { it.id } + row.sourceNodes.last().id
                                        )
                                    },
                                    onUpdate = { updatedNode ->
                                        onUpdateMessage(resolveGroupedNodeUpdate(row.sourceNodes, updatedNode))
                                    },
                                    onUpdateTtsMessage = onUpdateTtsMessage,
                                    isFavorite = source.isFavorite,
                                    onToggleFavorite = {
                                        onToggleFavorite?.invoke(resolveGroupedFavoriteTarget(row.sourceNodes))
                                    },
                                    onTranslate = onTranslate,
                                    onClearTranslation = onClearTranslation,
                                    onTranslateChatVoiceSegment = onTranslateChatVoiceSegment,
                                    onClearChatVoiceSegmentTranslation = onClearChatVoiceSegmentTranslation,
                                    onToolApproval = onToolApproval,
                                    onToolAnswer = onToolAnswer,
                                    onOpenVoiceCallRecord = onOpenVoiceCallRecord,
                                    onOpenMcpTaskRecord = onOpenMcpTaskRecord,
                                    lastMessage = row.sourceNodes.any { it.id == lastMessageNodeId },
                                )
                            }
                            if (displayItem.pollingGroup) {
                                McpReplyBubble(
                                    nodes = displayItem.sourceNodes,
                                    assistant = assistant,
                                    model = displayItem.sourceNodes.last().currentMessage.modelId?.let(modelById::get),
                                    targetId = targetId ?: activeMessageSearch?.nodeId,
                                    onQuote = onQuote?.let { submit ->
                                        { origin ->
                                            displayItem.pollingQuote(conversation, origin) { text ->
                                                text.replaceRegexes(assistant, AssistantAffectScope.ASSISTANT,
                                                    visual = true, lorebooks = settings.lorebooks)
                                            }?.let(submit)
                                        }
                                    },
                                    onOpenLedger = onOpenMcpTaskRecord,
                                ) { origin, close ->
                                    renderMessage(ChatMessageDisplayItem(origin, listOf(origin), true, false), close)
                                }
                            } else {
                                renderMessage(displayItem) {}
                            }
                        }
                    }
                }
            }

            if (!loading && assistant?.allowConversationSystemPrompt == true && onConversationSystemPromptChange != null) {
                item(key = "ConversationSystemPrompt") {
                    ConversationSystemPromptButton(
                        customSystemPrompt = conversation.customSystemPrompt,
                        onSystemPromptChange = onConversationSystemPromptChange,
                        onEditorVisibilityChange = { systemPromptEditorVisible = it },
                    )
                }
            }

            if (loading) {
                item(LoadingIndicatorKey) {
                    Row(
                        modifier = Modifier.padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RabbitLoadingIndicator(
                            modifier = Modifier.size(28.dp)
                        )
                        AnimatedContent(
                            targetState = processingStatus,
                            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                            label = "Processing status",
                        ) { status ->
                            if (!status.isNullOrBlank()) {
                                Text(
                                    text = status,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // 为了能正确滚动到这
            item(ScrollBottomKey) {
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                )
            }
            }
                }
        }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // 错误消息卡片
            ErrorCardsDisplay(
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onOpenCompressContext = onOpenCompressContext,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(5f)
            )

            // 完成选择
            AnimatedVisibility(
                visible = selecting,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -(48).dp),
                enter = slideInVertically(
                    initialOffsetY = { it * 2 },
                ),
                exit = slideOutVertically(
                    targetOffsetY = { it * 2 },
                ),
            ) {
                HorizontalFloatingToolbar(
                    expanded = true,
                ) {
                    Tooltip(
                        tooltip = {
                            Text("Clear selection")
                        }
                    ) {
                        IconButton(
                            onClick = {
                                selecting = false
                                selectedItems.clear()
                            }
                        ) {
                            Icon(HugeIcons.Cancel01, null)
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text("Select all")
                        }
                    ) {
                        IconButton(
                            onClick = {
                                if (selectedItems.isNotEmpty()) {
                                    selectedItems.clear()
                                } else {
                                    selectedItems.addAll(displayedMessageNodes.map { it.id })
                                }
                            }
                        ) {
                            Icon(HugeIcons.CursorPointer01, null)
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text("Confirm")
                        }
                    ) {
                        FilledIconButton(
                            onClick = {
                                selecting = false
                                val messages = conversation.messageNodes.filter { it.id in selectedItems }
                                if (messages.isNotEmpty()) {
                                    showExportSheet = true
                                }
                            }
                        ) {
                            Icon(HugeIcons.Tick01, null)
                        }
                    }
                }
            }

            // 导出对话框
            ChatExportSheet(
                visible = showExportSheet,
                onDismissRequest = {
                    showExportSheet = false
                    selectedItems.clear()
                },
                conversation = conversation,
                selectedMessages = conversation.messageNodes.filter { it.id in selectedItems }
                    .map { it.currentMessage }
            )

            val captureProgress = LocalScrollCaptureInProgress.current

            val offerJump = settings.displaySetting.showMessageJumper && !captureProgress && !selecting
            if (offerJump && !tailVisible && !state.isScrollInProgress && !isRecentScroll &&
                loading && errors.isEmpty() && conversation.chatSuggestions.isEmpty()
            ) {
                FilledIconButton(
                    modifier = Modifier.align(Alignment.BottomCenter),
                    onClick = {
                        val end = state.layoutInfo.totalItemsCount - 1
                        if (end >= 0) scope.launch { state.scrollToItem(end) }
                    },
                ) {
                    Icon(HugeIcons.ArrowDownDouble, stringResource(R.string.chat_page_scroll_to_bottom))
                }
            }

            // 消息快速跳转
            MessageJumper(
                show = isRecentScroll && !state.isScrollInProgress && settings.displaySetting.showMessageJumper && !captureProgress,
                onLeft = settings.displaySetting.messageJumperOnLeft,
                scope = scope,
                state = state
            )

            // Suggestion
            if (conversation.chatSuggestions.isNotEmpty() && !captureProgress) {
                ChatSuggestionsRow(
                    conversation = conversation,
                    onClickSuggestion = onClickSuggestion,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }
    }
}

@Composable
private fun CompressedSummaryCard(
    summary: String,
    autoCompressEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "滚动摘要",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
                Text(
                    text = if (autoCompressEnabled) "自动" else "手动",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.72f),
                )
            }
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun buildHighlightedText(
    text: String,
    query: String,
    highlightColor: Color,
    highlightTextColor: Color,
): AnnotatedString {
    if (query.isBlank()) {
        return AnnotatedString(text)
    }

    return buildAnnotatedString {
        var startIndex = 0
        var index = text.indexOf(query, startIndex, ignoreCase = true)

        while (index >= 0) {
            // 添加高亮前的文本
            append(text.substring(startIndex, index))

            // 添加高亮文本
            withStyle(
                style = SpanStyle(
                    background = highlightColor,
                    color = highlightTextColor,
                )
            ) {
                append(text.substring(index, index + query.length))
            }

            startIndex = index + query.length
            index = text.indexOf(query, startIndex, ignoreCase = true)
        }

        // 添加剩余文本
        if (startIndex < text.length) {
            append(text.substring(startIndex))
        }
    }
}

@Composable
private fun ChatListPreview(
    innerPadding: PaddingValues,
    conversation: Conversation,
    live: Conversation,
    archive: ArchivedHistory?,
    historyMatches: suspend (String) -> List<HistoryPreview>,
    showCompressedMessages: Boolean,
    settings: Settings,
    hazeState: HazeState,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onJumpToMessage: (Uuid, String) -> Unit
) {
    val liquidGlass = LocalLiquidGlass.current.enabled
    var searchQuery by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val searchArchive = showCompressedMessages && live.hasUnloadedCompressedNodes
    var matches by remember(searchQuery, live.id, live.compressedMessageNodeIds, searchArchive) {
        mutableStateOf(emptyList<HistoryPreview>())
    }
    LaunchedEffect(searchQuery, live.id, live.compressedMessageNodeIds, searchArchive) {
        if (searchArchive && searchQuery.isNotBlank()) {
            delay(250)
            matches = historyMatches(searchQuery)
        }
    }

    val filteredMessages = remember(conversation.messageNodes, live.messageNodes, live.compressedMessageNodeIds,
        matches, searchQuery, showCompressedMessages, searchArchive) {
        live.historyPreviews(conversation, searchQuery, showCompressedMessages, matches)
    }
    val currentPreviews by rememberUpdatedState(filteredMessages)
    val currentLive by rememberUpdatedState(live)
    LaunchedEffect(archive, searchQuery) {
        if (archive == null || searchQuery.isNotBlank()) return@LaunchedEffect
        if (archive.empty) archive.load(currentLive)
        snapshotFlow {
            val visible = list.layoutInfo.visibleItemsInfo
            if (visible.isEmpty()) return@snapshotFlow null
            val keys = visible.mapNotNull { it.key as? Uuid }
            archive.boundary(currentPreviews.nearVisibleRows(keys) { it.id }.map { it.id })
        }.collect { edge ->
            if (edge != null) archive.load(currentLive, edge.anchor, edge.direction)
        }
    }

    Column(
        modifier = Modifier
            .padding(
                top = innerPadding.calculateTopPadding(),
                bottom = if (liquidGlass) innerPadding.calculateBottomPadding() else 0.dp,
            )
            .fillMaxSize()
            .then(if (liquidGlass) Modifier.clipToBounds() else Modifier)
            .hazeSource(state = hazeState),
    ) {
        // 搜索框
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = { Text(stringResource(R.string.history_page_search)) },
            leadingIcon = {
                Icon(
                    imageVector = HugeIcons.Search01,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = "Clear",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            },
            singleLine = true,
            shape = CircleShape,
            maxLines = 1,
        )

        // 消息预览
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(16.dp) + PaddingValues(bottom = 32.dp + if (liquidGlass) 0.dp else innerPadding.calculateBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            items(
                items = filteredMessages,
                key = { node -> node.id },
            ) { node ->
                val isUser = node.user
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (!isUser) Modifier.padding(end = 24.dp) else Modifier
                        ),
                    horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (isUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Row(
                            modifier = Modifier
                                .clickable {
                                    Log.i(HISTORY_SEARCH_TAG, "preview row clicked node=${node.id} queryLength=${searchQuery.length} showCompressed=$showCompressedMessages")
                                    onJumpToMessage(node.id, searchQuery)
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val highlightColor = MaterialTheme.colorScheme.tertiaryContainer
                            val highlightTextColor = MaterialTheme.colorScheme.onTertiaryContainer
                            val highlightedText = remember(searchQuery, node, highlightColor, highlightTextColor) {
                                buildHighlightedText(
                                    text = node.text,
                                    query = searchQuery,
                                    highlightColor = highlightColor,
                                    highlightTextColor = highlightTextColor,
                                )
                            }
                            Text(
                                text = highlightedText,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatSuggestionsRow(
    modifier: Modifier = Modifier,
    conversation: Conversation,
    onClickSuggestion: (String) -> Unit
) {
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(conversation.chatSuggestions) { suggestion ->
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable {
                        onClickSuggestion(suggestion)
                    }
                    .background(MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp))
                    .padding(vertical = 4.dp, horizontal = 8.dp),
            ) {
                Text(
                    text = suggestion,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
private fun BoxScope.MessageJumper(
    show: Boolean,
    onLeft: Boolean,
    scope: CoroutineScope,
    state: LazyListState
) {
    AnimatedVisibility(
        visible = show,
        modifier = Modifier.align(if (onLeft) Alignment.CenterStart else Alignment.CenterEnd),
        enter = slideInHorizontally(
            initialOffsetX = { if (onLeft) -it * 2 else it * 2 },
        ),
        exit = slideOutHorizontally(
            targetOffsetX = { if (onLeft) -it * 2 else it * 2 },
        )
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                onClick = {
                    scope.launch {
                        state.scrollToItem(0)
                    }
                },
                shape = CircleShape,
                tonalElevation = 4.dp,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowUpDouble,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    scope.launch {
                        state.animateScrollToItem(
                            (state.firstVisibleItemIndex - 1).fastCoerceAtLeast(
                                0
                            )
                        )
                    }
                },
                shape = CircleShape,
                tonalElevation = 4.dp,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowUp01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    scope.launch {
                        state.animateScrollToItem(state.firstVisibleItemIndex + 1)
                    }
                },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    scope.launch {
                        state.scrollToItem(state.layoutInfo.totalItemsCount - 1)
                    }
                },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f),
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowDownDouble,
                    contentDescription = stringResource(R.string.chat_page_scroll_to_bottom),
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
        }
    }
}
