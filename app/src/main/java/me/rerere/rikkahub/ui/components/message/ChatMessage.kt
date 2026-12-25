package me.rerere.rikkahub.ui.components.message

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastForEachIndexed
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.voice.voiceCallRecord
import me.rerere.rikkahub.data.voice.chatVoiceReply
import me.rerere.rikkahub.data.voice.withEditedChatVoiceReplySegments
import me.rerere.rikkahub.data.voice.chatVoiceReplyDraft
import me.rerere.rikkahub.data.voice.hasChatVoiceReplyTool
import me.rerere.rikkahub.data.voice.hasChatVoiceReplyToolError
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Video01
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.hugeicons.stroke.Voice
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.hasScriptedLorebookHtml
import me.rerere.rikkahub.data.model.memoryScope
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.voice.withoutVoiceCallAudioTagsForChatDisplay
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.LocalElevenLabsAudioTagAnnotations
import me.rerere.rikkahub.ui.components.richtext.LocalMarkdownSearchTarget
import me.rerere.rikkahub.ui.components.richtext.buildMarkdownPreviewHtml
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.hooks.rememberChatTtsPlayback
import me.rerere.rikkahub.ui.theme.LocalChatFontFamily
import me.rerere.rikkahub.ui.theme.LocalLiquidGlass
import me.rerere.rikkahub.ui.theme.liquidGlassChrome
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import me.rerere.rikkahub.ui.theme.extendColors
import me.rerere.rikkahub.utils.toChatTtsText
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.base64Encode
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.stripMarkdown
import me.rerere.rikkahub.utils.urlDecode
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun ChatMessage(
    node: MessageNode,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    model: Model? = null,
    assistant: Assistant? = null,
    lastMessage: Boolean = false,
    allowActions: Boolean = true,
    showGenerationSpeed: Boolean = true,
    onFork: () -> Unit,
    onRegenerate: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onUpdate: (MessageNode) -> Unit,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onTranslateChatVoiceSegment: ((UIMessage, Int, String, Locale) -> Unit)? = null,
    onClearChatVoiceSegmentTranslation: ((UIMessage, Int) -> Unit)? = null,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onOpenVoiceCallRecord: ((String) -> Unit)? = null,
    onUpdateTtsMessage: (messageId: kotlin.uuid.Uuid, transform: (UIMessage) -> UIMessage) -> Unit = { _, _ -> },
    hideThinkingAndToolCardsInChat: Boolean = false,
    onQuote: ((String?) -> Unit)? = null,
    onLocateQuote: ((MessageQuote) -> Unit)? = null,
) {
    val message = node.messages[node.selectIndex]
    val chatVoiceReply = message.chatVoiceReply()
    val chatVoiceReplyDraft = message.chatVoiceReplyDraft()
    val pendingChatVoiceReply = chatVoiceReply == null &&
        !message.hasChatVoiceReplyToolError() &&
        ((chatVoiceReplyDraft != null && (message.hasChatVoiceReplyTool() || loading)) ||
            (message.hasChatVoiceReplyTool() && loading))
    val voiceCallRecord = message.voiceCallRecord()
    if (voiceCallRecord != null) {
        if (voiceCallRecord.cardAnchor) {
            val liquidGlass = LocalLiquidGlass.current.enabled
            val shape = RoundedCornerShape(14.dp)
            Surface(
                shape = shape,
                color = if (liquidGlass) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = modifier.then(if (liquidGlass) Modifier.liquidGlassChrome(shape) else Modifier).combinedClickable(
                    onClick = { onOpenVoiceCallRecord?.invoke(voiceCallRecord.callId) },
                    onLongClick = onDelete,
                ),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(HugeIcons.Voice, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("通话记录", style = MaterialTheme.typography.labelLarge)
                    Text(formatVoiceCallDuration(voiceCallRecord.durationSeconds), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        return
    }
    if (hideThinkingAndToolCardsInChat && !loading && message.role == MessageRole.ASSISTANT &&
        message.quote == null && chatVoiceReply == null && !pendingChatVoiceReply && message.translation == null &&
        message.annotations.none { it is UIMessageAnnotation.UrlCitation || it is UIMessageAnnotation.StreamOutputStopped } &&
        !message.parts.hasChatDisplayContent(message.annotations, hideThinkingAndToolCards = true)
    ) {
        return
    }
    val appSettings = LocalSettings.current
    val settings = appSettings.displaySetting
    val imessageStyle = assistant?.imessageChatStyle == true
    val chatTts = rememberChatTtsPlayback()
    val chatFontFamily = LocalChatFontFamily.current ?: rememberChatFontFamily(settings)
    val textStyle = LocalTextStyle.current.copy(
        fontSize = LocalTextStyle.current.fontSize * settings.fontSizeRatio,
        lineHeight = LocalTextStyle.current.lineHeight * settings.fontSizeRatio,
        fontFamily = chatFontFamily
    )
    var showActionsSheet by remember(message.id, allowActions) { mutableStateOf(false) }
    var showVoiceReplyEditor by remember(message.id) { mutableStateOf(false) }
    var showSelectCopySheet by remember { mutableStateOf(false) }
    val navController = LocalNavController.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (!imessageStyle && !message.parts.isEmptyUIMessage()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                ChatMessageAssistantAvatar(
                    message = message,
                    model = model,
                    assistant = assistant,
                    loading = loading,
                    modifier = Modifier.weight(1f)
                )
                ChatMessageUserAvatar(
                    message = message,
                    avatar = settings.userAvatar,
                    nickname = settings.userNickname,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        message.quote?.let { quote ->
            MessageQuoteCard(quote, assistant?.name.orEmpty(), message.role, settings.userNickname, onLocateQuote)
        }
        ProvideTextStyle(textStyle) {
            val onTtsSpeak: ((String) -> Unit)? = if (message.role == MessageRole.ASSISTANT) {
                { text ->
                    chatTts.speak(
                        message = message,
                        text = text,
                        onUpdateMessage = onUpdateTtsMessage,
                    )
                }
            } else {
                null
            }
            when {
                chatVoiceReply != null && message.role == MessageRole.ASSISTANT -> {
                    ChatVoiceReplyMessageContent(
                        message = message,
                        reply = chatVoiceReply,
                        assistant = assistant,
                        model = model,
                        loading = loading,
                        onTtsSpeak = onTtsSpeak,
                        onTranslateSegment = onTranslateChatVoiceSegment,
                        onClearSegmentTranslation = onClearChatVoiceSegmentTranslation,
                        onToolApproval = onToolApproval,
                        onToolAnswer = onToolAnswer,
                        hideThinkingAndToolCardsInChat = hideThinkingAndToolCardsInChat,
                    )
                }

                pendingChatVoiceReply && message.role == MessageRole.ASSISTANT -> {
                    val imageStack = remember(message.parts, message.annotations) {
                        val toolReceipts = message.annotations
                            .filterIsInstance<UIMessageAnnotation.HeartbeatToolCalls>().flatMap { it.calls }
                        projectMessageImageStack((toolReceipts + message.parts).groupMessageParts())
                    }
                    imageStack?.let { ChatImageStack(it.images) }
                    ChatVoiceReplyPendingContent(
                        textSegments = chatVoiceReplyDraft?.segments.orEmpty().filter {
                            it.type == me.rerere.ai.ui.ChatVoiceReplySegmentType.TEXT
                        }.takeIf { loading }.orEmpty(),
                        assistant = assistant,
                        loading = loading,
                        onTtsSpeak = onTtsSpeak,
                    )
                }

                else -> {
                    MessagePartsBlock(
                        assistant = assistant,
                        role = message.role,
                        parts = if (message.role == MessageRole.ASSISTANT) {
                            message.parts.withoutVoiceCallAudioTagsForChatDisplay()
                        } else {
                            message.parts
                        },
                        annotations = message.annotations,
                        loading = loading,
                        showElevenLabsAudioTagAnnotations = false,
                        model = model,
                        onToolApproval = onToolApproval,
                        onToolAnswer = onToolAnswer,
                        hideThinkingAndToolCardsInChat = hideThinkingAndToolCardsInChat,
                        onUserMessageClick = if (message.role == MessageRole.USER) onEdit else null,
                        onQuote = onQuote,
                        onTtsSpeak = onTtsSpeak,
                    )
                }
            }

            message.interruptedBy?.let { reason ->
                val notice = when (reason) {
                    "SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "CONTENT_FILTER",
                    "IMAGE_SAFETY", "IMAGE_PROHIBITED_CONTENT", "REFUSAL" -> R.string.reply_stopped_safety
                    "MAX_TOKENS", "MAX_OUTPUT_TOKENS", "LENGTH", "MODEL_CONTEXT_WINDOW_EXCEEDED" ->
                        R.string.reply_stopped_limit
                    else -> R.string.reply_stopped_server
                }
                Text(
                    text = stringResource(notice, reason),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (message.annotations.any { it is UIMessageAnnotation.StreamOutputStopped }) {
                Text(
                    text = stringResource(R.string.generation_repetition_stopped),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            message.translation?.takeIf { chatVoiceReply == null }?.let { translation ->
                CollapsibleTranslationText(
                    content = translation,
                    onClickCitation = {}
                )
            }
        }

        val showActions = allowActions && if (pendingChatVoiceReply) {
            false
        } else if (lastMessage) {
            !loading
        } else {
            message.parts.isEmptyUIMessage().not()
        }

        AnimatedVisibility(
            visible = showActions,
            enter = slideInVertically { it / 2 } + fadeIn(),
            exit = slideOutVertically { it / 2 } + fadeOut()
        ) {
            Column(
                modifier = Modifier.animateContentSize()
                    .alpha(if (imessageStyle) 0.55f else 1f)
                    .padding(
                        start = if (imessageStyle && message.role != MessageRole.USER) 6.dp else 0.dp,
                        end = if (imessageStyle && message.role == MessageRole.USER) 6.dp else 0.dp,
                    )
            ) {
                ChatMessageActionButtons(
                    message = message,
                    onRegenerate = onRegenerate,
                    node = node,
                    onUpdate = onUpdate,
                    onOpenActionSheet = {
                        showActionsSheet = true
                    },
                    onTtsSpeak = { text ->
                        chatTts.speak(
                            message = message,
                            text = text,
                            onUpdateMessage = onUpdateTtsMessage,
                        )
                    },
                    onTranslate = onTranslate.takeIf { chatVoiceReply == null },
                    onClearTranslation = onClearTranslation
                )
            }
        }

        if (!pendingChatVoiceReply) {
            ProvideTextStyle(textStyle) {
                ChatMessageNerdLine(
                    message = message,
                    showGenerationSpeed = showGenerationSpeed,
                )
            }
        }
    }
    if (showActionsSheet && allowActions) {
        ChatMessageActionsSheet(
            message = message,
            onQuote = onQuote?.let { quote -> { quote(null) } },
            onEdit = { if (chatVoiceReply != null) showVoiceReplyEditor = true else onEdit() },
            onDelete = onDelete,
            deleteLabel = if (chatVoiceReply != null) stringResource(R.string.chat_voice_reply_delete_entire_reply) else stringResource(R.string.delete),
            onShare = onShare,
            onFork = onFork,
            model = model,
            onSelectAndCopy = {
                showSelectCopySheet = true
            },
            isFavorite = isFavorite,
            onToggleFavorite = onToggleFavorite,
            onWebViewPreview = {
                val textContent = message.parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()
                if (textContent.isNotBlank()) {
                    val htmlContent = buildMarkdownPreviewHtml(
                        context = context,
                        markdown = textContent,
                        colorScheme = colorScheme
                    )
                    navController.navigate(Screen.WebView(content = htmlContent.base64Encode()))
                }
            },
            onDismissRequest = {
                showActionsSheet = false
            }
        )
    }

    if (showVoiceReplyEditor && chatVoiceReply != null) {
        ChatVoiceReplyEditor(
            reply = chatVoiceReply,
            onSave = { segments ->
                val edited = message.withEditedChatVoiceReplySegments(segments).copy(id = kotlin.uuid.Uuid.random())
                onUpdate(node.copy(messages = node.messages + edited, selectIndex = node.messages.size))
                showVoiceReplyEditor = false
            },
            onDismiss = { showVoiceReplyEditor = false },
        )
    }

    if (showSelectCopySheet) {
        ChatMessageCopySheet(
            message = message,
            onDismissRequest = {
                showSelectCopySheet = false
            }
        )
    }
}
@OptIn(FlowPreview::class)
@Composable
internal fun MessagePartsBlock(
    assistant: Assistant?,
    role: MessageRole,
    model: Model?,
    parts: List<UIMessagePart>,
    annotations: List<UIMessageAnnotation>,
    loading: Boolean,
    showElevenLabsAudioTagAnnotations: Boolean,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onUserMessageClick: (() -> Unit)? = null,
    onTtsSpeak: ((String) -> Unit)? = null,
    hideThinkingAndToolCardsInChat: Boolean = false,
    onQuote: ((String?) -> Unit)? = null,
) {
    val context = LocalContext.current
    val contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)

    // 消息输出HapticFeedback
    val hapticFeedback = LocalHapticFeedback.current
    val settings = LocalSettings.current
    val imessageStyle = assistant?.imessageChatStyle == true
    val liquidGlass = LocalLiquidGlass.current.enabled
    val quoteWhole = onQuote?.let { quote -> { quote(null) } }
    val partsState by rememberUpdatedState(parts)

    val handleClickCitation: (String) -> Unit = remember {
        handler@{ citationId ->
            partsState.forEach { part ->
                if (part is UIMessagePart.Tool && part.toolName == "search_web" && part.isExecuted) {
                    val outputText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    val items =
                        runCatching { JsonInstant.parseToJsonElement(outputText).jsonObject["items"]?.jsonArray }.getOrNull()
                            ?: return@forEach
                    items.forEach { item ->
                        val id = item.jsonObject["id"]?.jsonPrimitive?.content ?: return@forEach
                        val url = item.jsonObject["url"]?.jsonPrimitive?.content ?: return@forEach
                        if (citationId == id) {
                            context.openUrl(url)
                            return@handler
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(settings.displaySetting) {
        snapshotFlow { partsState }
            .debounce(50.milliseconds)
            .collect { parts ->
                if (parts.isNotEmpty() && loading && settings.displaySetting.enableMessageGenerationHapticEffect) {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                }
            }
    }

    // Render parts in original order (group thinking/tool as chain-of-thought)
    val heartbeatTools = remember(annotations) {
        annotations.filterIsInstance<UIMessageAnnotation.HeartbeatToolCalls>().flatMap { it.calls }
    }
    val momentsAssistant = role == MessageRole.ASSISTANT && assistant?.momentsChatStyle == true
    val groupedParts = remember(parts, heartbeatTools, momentsAssistant, assistant, settings.lorebooks) {
        val orderedParts = if (momentsAssistant) {
            parts.map { part ->
                if (part is UIMessagePart.Text) {
                    part.copy(text = part.text.replaceRegexes(
                        assistant = assistant,
                        scope = AssistantAffectScope.ASSISTANT,
                        visual = true,
                        lorebooks = settings.lorebooks,
                    ))
                } else {
                    part
                }
            }.combineAdjacentAssistantTextParts()
        } else {
            parts
        }
        (heartbeatTools + orderedParts).groupMessageParts()
    }
    val stickerParts = remember(groupedParts, annotations, role) {
        if (role == MessageRole.ASSISTANT || role == MessageRole.USER) {
            projectStickers(groupedParts, annotations)
        } else emptyMap()
    }
    val assistantBubblePlans = remember(groupedParts, momentsAssistant, stickerParts) {
        var remaining = MAX_ASSISTANT_TEXT_BUBBLES
        if (!momentsAssistant) {
            emptyMap()
        } else {
            buildMap {
                groupedParts.filterIsInstance<MessagePartBlock.ContentBlock>().forEach { block ->
                    val text = block.part as? UIMessagePart.Text ?: return@forEach
                    if (block.index in stickerParts) return@forEach
                    val segments = text.text.splitAssistantTextSegments(remaining)
                    remaining -= segments.size
                    put(block.index, AssistantBubblePlan(text.text, segments))
                }
            }
        }
    }
    val imageStack = remember(groupedParts) { projectMessageImageStack(groupedParts) }
    val imageStackInsertionIndex = remember(groupedParts, imageStack, hideThinkingAndToolCardsInChat) {
        projectMessageImageStackInsertionIndex(groupedParts, imageStack, hideThinkingAndToolCardsInChat)
    }
    val displayedParts = remember(groupedParts, hideThinkingAndToolCardsInChat) {
        groupedParts.forChatDisplay(hideThinkingAndToolCardsInChat)
    }
    if (imageStack != null && imageStackInsertionIndex == 0 && displayedParts.isNotEmpty()) {
        ChatImageStack(imageStack.images)
    }
    displayedParts.fastForEachIndexed { index, block ->
        when (block) {
            is MessagePartBlock.ThinkingBlock -> {
                if (block.steps.isNotEmpty()) {
                    val isReasoningOnlyBlock = block.steps.fastAll { it is ThinkingStep.ReasoningStep }
                    CompositionLocalProvider(LocalMarkdownSearchTarget provides null) {
                        ChainOfThought(
                            modifier = Modifier.animateContentSize(),
                            steps = block.steps,
                            collapsedAdaptiveWidth = isReasoningOnlyBlock,
                        ) { step ->
                            when (step) {
                                is ThinkingStep.ReasoningStep -> {
                                    key(step.reasoning.createdAt) {
                                        ChatMessageReasoningStep(
                                            reasoning = step.reasoning,
                                            model = model,
                                            assistant = assistant,
                                            collapsedAdaptiveWidth = isReasoningOnlyBlock,
                                        )
                                    }
                                }

                                is ThinkingStep.ToolStep -> {
                                    key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                        val readOnlyReceipt = heartbeatTools.any { it === step.tool }
                                        ChatMessageToolStep(
                                            tool = step.tool,
                                            memoryScope = assistant?.memoryScope?.takeUnless { readOnlyReceipt },
                                            loading = loading && !step.tool.isExecuted,
                                            onToolApproval = onToolApproval?.takeUnless { readOnlyReceipt },
                                            onToolAnswer = onToolAnswer?.takeUnless { readOnlyReceipt },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            is MessagePartBlock.ContentBlock -> key(block.index) {
                when (val part = block.part) {
                    is UIMessagePart.Text -> {
                        if (role == MessageRole.USER && block.index in stickerParts) {
                            StickerContent(
                                stickerParts.getValue(block.index),
                                onQuote = quoteWhole,
                                onTextClick = onUserMessageClick,
                            ) { text -> Text(text) }
                        } else if (role == MessageRole.USER) {
                            val userContent = part.text.replaceRegexes(
                                assistant = assistant,
                                scope = AssistantAffectScope.USER,
                                visual = true,
                            )
                            if (assistant?.momentsChatStyle == true) {
                                UserTextParagraphs(
                                    imessageStyle = imessageStyle,
                                    content = userContent,
                                    onClickCitation = handleClickCitation,
                                    selectionEnabled = !loading,
                                    onClick = onUserMessageClick,
                                    onQuote = onQuote,
                                )
                            } else {
                                val userTextContent = @Composable {
                                    if (imessageStyle) {
                                        ImessageBubble(
                                            isUser = true,
                                            modifier = Modifier.animateContentSize(),
                                            onClick = onUserMessageClick,
                                            onLongClick = quoteWhole,
                                        ) {
                                            MarkdownBlock(content = userContent, onClickCitation = handleClickCitation)
                                        }
                                    } else {
                                        MessageBubbleSurface(
                                            modifier = Modifier.animateContentSize(),
                                            shape = ChatMessageBubbleShape,
                                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                                            onClick = { onUserMessageClick?.invoke() },
                                            onLongClick = quoteWhole,
                                        ) {
                                            Column(modifier = Modifier.padding(8.dp)) {
                                                MarkdownBlock(
                                                    content = userContent,
                                                    onClickCitation = handleClickCitation
                                                )
                                            }
                                        }
                                    }
                                }
                                if (loading || onQuote != null) {
                                    userTextContent()
                                } else {
                                    SelectionContainer {
                                        userTextContent()
                                    }
                                }
                            }
                        } else if (block.index in stickerParts) {
                            StickerContent(stickerParts.getValue(block.index), onQuote = quoteWhole) { text ->
                                AssistantTextContent(
                                    content = if (momentsAssistant) text else text.replaceRegexes(
                                        assistant, AssistantAffectScope.ASSISTANT, visual = true, lorebooks = settings.lorebooks,
                                    ),
                                    onClickCitation = handleClickCitation,
                                    selectionEnabled = !loading && onQuote == null,
                                    showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
                                    showParagraphTtsButtons = settings.displaySetting.showParagraphTtsButtons,
                                    paragraphBubbleMode = momentsAssistant,
                                    onTtsSpeak = onTtsSpeak,
                                    renderScriptedHtml = assistant?.hasScriptedLorebookHtml(settings.lorebooks) == true,
                                )
                            }
                        } else {
                            val bubblePlan = assistantBubblePlans[block.index]
                            val assistantContent = bubblePlan?.content ?: part.text.replaceRegexes(
                                assistant = assistant,
                                scope = AssistantAffectScope.ASSISTANT,
                                visual = true,
                                lorebooks = settings.lorebooks,
                            )
                            val renderScriptedHtml = assistant?.hasScriptedLorebookHtml(settings.lorebooks) == true
                            if (bubblePlan != null && (bubblePlan.segments.isNotEmpty() || !imessageStyle)) {
                                val segments = bubblePlan.segments
                                AssistantTextContent(
                                    content = assistantContent,
                                    modifier = if (segments.isEmpty()) Modifier.bubbleClicks(null, quoteWhole) else Modifier,
                                    onClickCitation = handleClickCitation,
                                    selectionEnabled = !loading && (segments.isNotEmpty() || onQuote == null),
                                    showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
                                    showParagraphTtsButtons = segments.isNotEmpty() &&
                                        settings.displaySetting.showParagraphTtsButtons,
                                    paragraphBubbleMode = segments.isNotEmpty(),
                                    imessageStyle = imessageStyle,
                                    paragraphSegments = segments,
                                    onQuote = onQuote,
                                    onTtsSpeak = onTtsSpeak,
                                    renderScriptedHtml = renderScriptedHtml,
                                )
                            } else if (imessageStyle) {
                                ImessageBubble(
                                    isUser = false,
                                    onLongClick = quoteWhole,
                                    modifier = Modifier.animateContentSize(),
                                ) {
                                    AssistantTextContent(
                                        content = assistantContent,
                                        onClickCitation = handleClickCitation,
                                        selectionEnabled = !loading && onQuote == null,
                                        showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
                                        showParagraphTtsButtons = settings.displaySetting.showParagraphTtsButtons,
                                        paragraphBubbleMode = false,
                                        onTtsSpeak = onTtsSpeak,
                                        renderScriptedHtml = renderScriptedHtml,
                                    )
                                }
                            } else if (settings.displaySetting.showAssistantBubble) {
                                MessageBubbleSurface(
                                    modifier = Modifier.animateContentSize(),
                                    shape = ChatMessageBubbleShape,
                                    containerColor = assistantMessageBubbleColor(),
                                    onLongClick = quoteWhole,
                                ) {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        AssistantTextContent(
                                            content = assistantContent,
                                            onClickCitation = handleClickCitation,
                                            selectionEnabled = !loading && onQuote == null,
                                            showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
                                            showParagraphTtsButtons = settings.displaySetting.showParagraphTtsButtons,
                                            paragraphBubbleMode = false,
                                            onTtsSpeak = onTtsSpeak,
                                            renderScriptedHtml = renderScriptedHtml,
                                        )
                                    }
                                }
                            } else {
                                AssistantTextContent(
                                    content = assistantContent,
                                    onClickCitation = handleClickCitation,
                                    selectionEnabled = !loading && onQuote == null,
                                    showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
                                    showParagraphTtsButtons = settings.displaySetting.showParagraphTtsButtons,
                                    paragraphBubbleMode = false,
                                    modifier = Modifier
                                        .animateContentSize()
                                        .bubbleClicks(null, quoteWhole),
                                    onTtsSpeak = onTtsSpeak,
                                    renderScriptedHtml = renderScriptedHtml,
                                )
                            }
                        }
                    }

                    is UIMessagePart.Video -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Box(modifier = Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                                Icon(HugeIcons.Video01, null)
                            }
                        }
                    }

                    is UIMessagePart.Audio -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.MusicNote03,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    is UIMessagePart.Image -> Unit

                    is UIMessagePart.Document -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    when (part.mime) {
                                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> {
                                            Icon(
                                                painter = painterResource(R.drawable.docx),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        "application/pdf" -> {
                                            Icon(
                                                painter = painterResource(R.drawable.pdf),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        else -> {
                                            Icon(
                                                imageVector = HugeIcons.File02,
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }

                                    Text(
                                        text = part.fileName,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 200.dp)
                                    )
                                }
                            }
                        }
                    }

                    else -> {
                        // Skip unknown part types (e.g., deprecated ToolCall, ToolResult, Search)
                    }
                }
            }

            is MessagePartBlock.NoticeBlock -> Text(
                text = block.message,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        }
        if (imageStack != null && index + 1 == imageStackInsertionIndex && index + 1 < displayedParts.size) {
            ChatImageStack(imageStack.images)
        }
    }
    if (imageStack != null && imageStackInsertionIndex == displayedParts.size) {
        ChatImageStack(imageStack.images)
    }

    // Annotations (always rendered at the end)
    val citationAnnotations = annotations.filterIsInstance<UIMessageAnnotation.UrlCitation>()
    if (citationAnnotations.isNotEmpty()) {
        Column(
            modifier = Modifier.animateContentSize(),
        ) {
            var expand by remember { mutableStateOf(false) }
            if (expand) {
                ProvideTextStyle(
                    MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.extendColors.gray8.copy(alpha = 0.65f)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .drawWithContent {
                                drawContent()
                                drawRoundRect(
                                    color = contentColor.copy(alpha = 0.2f),
                                    size = Size(width = 10f, height = size.height),
                                )
                            }
                            .padding(start = 16.dp)
                            .padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        citationAnnotations.fastForEachIndexed { index, annotation ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Favicon(annotation.url, modifier = Modifier.size(20.dp))
                                Text(
                                    text = buildAnnotatedString {
                                        append("${index + 1}. ")
                                        withLink(LinkAnnotation.Url(annotation.url)) {
                                            append(annotation.title.urlDecode())
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
            TextButton(
                onClick = {
                    expand = !expand
                }
            ) {
                Text(stringResource(R.string.citations_count, citationAnnotations.size))
            }
        }
    }
}
@Composable
private fun UserTextParagraphs(
    imessageStyle: Boolean,
    content: String,
    onClickCitation: (String) -> Unit,
    selectionEnabled: Boolean,
    onClick: (() -> Unit)?,
    onQuote: ((String?) -> Unit)?,
) {
    val liquidGlass = LocalLiquidGlass.current.enabled
    val segments = remember(content) {
        content.splitAssistantTextSegments()
    }

    Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(if (imessageStyle) 5.dp else 8.dp),
    ) {
        segments.fastForEachIndexed { index, segment ->
            when (segment) {
                AssistantTextSegment.Divider -> {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 4.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                    )
                }

                is AssistantTextSegment.Paragraph -> {
                    val quoteSegment = onQuote?.let { quote -> { quote(segment.text) } }
                    if (imessageStyle) {
                        ImessageBubble(
                            isUser = true,
                            hasTail = index == segments.indexOfLast { it is AssistantTextSegment.Paragraph },
                            modifier = Modifier.animateContentSize(),
                            onClick = onClick,
                            onLongClick = quoteSegment,
                        ) {
                            if (selectionEnabled && onQuote == null) {
                                SelectionContainer {
                                    MarkdownBlock(content = segment.text, onClickCitation = onClickCitation)
                                }
                            } else {
                                MarkdownBlock(content = segment.text, onClickCitation = onClickCitation)
                            }
                        }
                    } else {
                        val shape = RoundedCornerShape(16.dp)
                        MessageBubbleSurface(
                            modifier = Modifier.animateContentSize(),
                            applyLiquidGlass = liquidGlass,
                            shape = shape,
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            onLongClick = quoteSegment,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            onClick = { onClick?.invoke() },
                        ) {
                            val paragraphContent: @Composable () -> Unit = {
                                Column(modifier = Modifier.padding(8.dp)) {
                                    MarkdownBlock(
                                        content = segment.text,
                                        onClickCitation = onClickCitation,
                                    )
                                }
                            }
                            if (selectionEnabled && onQuote == null) {
                                SelectionContainer {
                                    paragraphContent()
                                }
                            } else {
                                paragraphContent()
                            }
                        }
                    }
                }

                is AssistantTextSegment.CodeBlock -> {
                    val codeBlockContent: @Composable () -> Unit = {
                        MarkdownBlock(
                            content = segment.text,
                            onClickCitation = onClickCitation,
                        )
                    }
                    if (selectionEnabled) {
                        SelectionContainer {
                            codeBlockContent()
                        }
                    } else {
                        codeBlockContent()
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantMarkdownBlock(
    content: String,
    onClickCitation: (String) -> Unit,
    showElevenLabsAudioTagAnnotations: Boolean,
    renderScriptedHtml: Boolean = false,
    modifier: Modifier = Modifier,
) {
    CompositionLocalProvider(
        LocalElevenLabsAudioTagAnnotations provides showElevenLabsAudioTagAnnotations,
    ) {
        MarkdownBlock(
            content = content,
            onClickCitation = onClickCitation,
            modifier = modifier,
            renderScriptedHtml = renderScriptedHtml,
        )
    }
}

@Composable
internal fun AssistantTextContent(
    content: String,
    onClickCitation: (String) -> Unit,
    selectionEnabled: Boolean,
    showElevenLabsAudioTagAnnotations: Boolean,
    showParagraphTtsButtons: Boolean,
    paragraphBubbleMode: Boolean,
    modifier: Modifier = Modifier,
    onTtsSpeak: ((String) -> Unit)? = null,
    renderScriptedHtml: Boolean = false,
    paragraphSegments: List<AssistantTextSegment>? = null,
    onQuote: ((String?) -> Unit)? = null,
    imessageStyle: Boolean = false,
) {
    if (paragraphBubbleMode) {
        AssistantTextParagraphs(
            imessageStyle = imessageStyle,
            paragraphSegments = paragraphSegments,
            onQuote = onQuote,
            content = content,
            onClickCitation = onClickCitation,
            modifier = modifier,
            selectionEnabled = selectionEnabled,
            showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
            showParagraphTtsButtons = showParagraphTtsButtons,
            paragraphBubbleMode = true,
            onTtsSpeak = onTtsSpeak,
            renderScriptedHtml = renderScriptedHtml,
        )
    } else if (showParagraphTtsButtons) {
        AssistantTextParagraphs(
            imessageStyle = false,
            content = content,
            onClickCitation = onClickCitation,
            modifier = modifier,
            selectionEnabled = selectionEnabled,
            showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
            showParagraphTtsButtons = true,
            paragraphBubbleMode = false,
            onTtsSpeak = onTtsSpeak,
            renderScriptedHtml = renderScriptedHtml,
        )
    } else if (selectionEnabled) {
        SelectionContainer(modifier = modifier) {
            AssistantMarkdownBlock(
                content = content,
                onClickCitation = onClickCitation,
                showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
                renderScriptedHtml = renderScriptedHtml,
            )
        }
    } else {
        AssistantMarkdownBlock(
            content = content,
            onClickCitation = onClickCitation,
            modifier = modifier,
            showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
            renderScriptedHtml = renderScriptedHtml,
        )
    }
}

@Composable
private fun AssistantTextParagraphs(
    imessageStyle: Boolean,
    content: String,
    onClickCitation: (String) -> Unit,
    modifier: Modifier = Modifier,
    selectionEnabled: Boolean = true,
    showElevenLabsAudioTagAnnotations: Boolean,
    showParagraphTtsButtons: Boolean,
    paragraphBubbleMode: Boolean,
    onTtsSpeak: ((String) -> Unit)? = null,
    renderScriptedHtml: Boolean = false,
    paragraphSegments: List<AssistantTextSegment>? = null,
    onQuote: ((String?) -> Unit)? = null,
) {
    val tts = LocalTTSState.current
    val isAvailable by tts.isAvailable.collectAsState()
    val displaySetting = LocalSettings.current.displaySetting
    val paragraphBubbleColor = assistantMessageBubbleColor()
    val liquidGlass = LocalLiquidGlass.current.enabled
    val segments = paragraphSegments ?: remember(content, paragraphBubbleMode) {
        content.splitAssistantTextSegments(
            maxSegments = if (paragraphBubbleMode) MAX_ASSISTANT_TEXT_BUBBLES else Int.MAX_VALUE,
        )
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(if (imessageStyle) 5.dp else 8.dp)
    ) {
        segments.fastForEachIndexed { index, segment ->
            when (segment) {
                AssistantTextSegment.Divider -> {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 4.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
                    )
                }

                is AssistantTextSegment.Paragraph -> {
                    val quoteSegment = onQuote?.let { quote -> { quote(segment.text) } }
                    val textToSpeak = remember(
                        segment.text,
                        displaySetting.ttsOnlyReadQuoted,
                        displaySetting.ttsEnglishOnly,
                    ) {
                        segment.text.toChatTtsText(
                            ttsOnlyReadQuoted = displaySetting.ttsOnlyReadQuoted,
                            ttsEnglishOnly = displaySetting.ttsEnglishOnly,
                        )
                    }
                    val canSpeak = isAvailable && textToSpeak.isNotBlank()
                    val paragraphContent: @Composable (Modifier) -> Unit = { rowModifier ->
                        Row(
                            modifier = rowModifier,
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Box(
                                modifier = if (showParagraphTtsButtons) {
                                    Modifier.weight(1f)
                                } else {
                                    Modifier
                                }
                            ) {
                                if (selectionEnabled && onQuote == null) {
                                    SelectionContainer {
                                        AssistantMarkdownBlock(
                                            content = segment.text,
                                            onClickCitation = onClickCitation,
                                            showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
                                            renderScriptedHtml = renderScriptedHtml,
                                        )
                                    }
                                } else {
                                    AssistantMarkdownBlock(
                                        content = segment.text,
                                        onClickCitation = onClickCitation,
                                        showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
                                        renderScriptedHtml = renderScriptedHtml,
                                    )
                                }
                            }
                            if (showParagraphTtsButtons) {
                                IconButton(
                                    enabled = canSpeak,
                                    onClick = {
                                        onTtsSpeak?.invoke(textToSpeak)
                                    },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.VolumeHigh,
                                        contentDescription = stringResource(R.string.tts),
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.onSurface.copy(
                                            alpha = if (canSpeak) 0.65f else 0.38f
                                        )
                                    )
                                }
                            }
                        }
                    }
                    if (imessageStyle) {
                        ImessageBubble(
                            isUser = false,
                            hasTail = index == segments.indexOfLast { it is AssistantTextSegment.Paragraph },
                            onLongClick = quoteSegment,
                        ) {
                            paragraphContent(Modifier)
                        }
                    } else if (paragraphBubbleMode) {
                        val shape = RoundedCornerShape(8.dp)
                        MessageBubbleSurface(
                            applyLiquidGlass = liquidGlass,
                            shape = shape,
                            containerColor = paragraphBubbleColor,
                            onLongClick = quoteSegment,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ) {
                            paragraphContent(
                                Modifier
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                            )
                        }
                    } else {
                        paragraphContent(
                            Modifier.fillMaxWidth()
                        )
                    }
                }

                is AssistantTextSegment.CodeBlock -> {
                    val codeBlockContent: @Composable () -> Unit = {
                        AssistantMarkdownBlock(
                            content = segment.text,
                            onClickCitation = onClickCitation,
                            showElevenLabsAudioTagAnnotations = showElevenLabsAudioTagAnnotations,
                            renderScriptedHtml = renderScriptedHtml,
                        )
                    }
                    if (selectionEnabled) {
                        SelectionContainer {
                            codeBlockContent()
                        }
                    } else {
                        codeBlockContent()
                    }
                }
            }
        }
    }
}

internal sealed interface AssistantTextSegment {
    data class Paragraph(val text: String) : AssistantTextSegment
    data class CodeBlock(val text: String) : AssistantTextSegment
    data object Divider : AssistantTextSegment
}

private val markdownDividerLineRegex = Regex("^[\\s\\u200B\\u200C\\u200D]*([-*_])(?:[\\s\\u200B\\u200C\\u200D]*\\1){2,}[\\s\\u200B\\u200C\\u200D]*$")
private val markdownCodeFenceLineRegex = Regex("^\\s{0,3}(`{3,}|~{3,}).*$")

private const val MAX_ASSISTANT_TEXT_BUBBLES = 40

private data class AssistantBubblePlan(val content: String, val segments: List<AssistantTextSegment>)

internal fun List<UIMessagePart>.combineAdjacentAssistantTextParts(): List<UIMessagePart> = buildList {
    val text = StringBuilder()
    var count = 0
    var first: UIMessagePart.Text? = null
    fun flush() {
        if (count == 1) add(requireNotNull(first))
        if (count > 1) add(UIMessagePart.Text(text.toString()))
        count = 0
        text.clear()
        first = null
    }
    for (part in this@combineAdjacentAssistantTextParts) {
        if (part is UIMessagePart.Text) {
            if (count == 0) first = part else text.append("\n\n")
            text.append(part.text)
            count++
        } else {
            flush()
            add(part)
        }
    }
    flush()
}

internal fun String.splitAssistantTextSegments(maxSegments: Int = Int.MAX_VALUE): List<AssistantTextSegment> {
    if (maxSegments <= 0) return emptyList()
    val segments = mutableListOf<AssistantTextSegment>()
    val paragraph = StringBuilder()
    val codeBlock = StringBuilder()
    var codeFence: String? = null
    var segmentStart = 0
    var finalBubbleStart = 0
    var overflow = false

    fun addSegment(segment: AssistantTextSegment) {
        if (segments.size == maxSegments) {
            overflow = true
            return
        }
        if (segments.size == maxSegments - 1) finalBubbleStart = segmentStart
        segments += segment
    }

    fun flushParagraph() {
        val text = paragraph.toString().trim()
        if (text.isNotBlank()) {
            addSegment(AssistantTextSegment.Paragraph(text))
        }
        paragraph.clear()
    }

    fun appendLine(builder: StringBuilder, line: String) {
        if (builder.isNotEmpty()) builder.appendLine()
        builder.append(line)
    }

    fun flushCodeBlock() {
        val text = codeBlock.toString().trimEnd()
        if (text.isNotBlank()) {
            addSegment(AssistantTextSegment.CodeBlock(text))
        }
        codeBlock.clear()
    }

    val trimmedStart = indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
    var sourceOffset = trimmedStart
    for (rawLine in trim().lineSequence()) {
        if (overflow) break
        val lineStart = sourceOffset
        sourceOffset += rawLine.length
        if (getOrNull(sourceOffset) == '\r') sourceOffset++
        if (getOrNull(sourceOffset) == '\n') sourceOffset++
        val fenceMarker = markdownCodeFenceLineRegex.matchEntire(rawLine)?.groupValues?.get(1)
        val openFence = codeFence
        if (openFence != null) {
            appendLine(codeBlock, rawLine)
            if (fenceMarker != null &&
                fenceMarker.first() == openFence.first() &&
                fenceMarker.length >= openFence.length
            ) {
                codeFence = null
                flushCodeBlock()
            }
            continue
        }

        if (fenceMarker != null) {
            flushParagraph()
            segmentStart = lineStart
            codeFence = fenceMarker
            appendLine(codeBlock, rawLine)
            continue
        }

        val line = rawLine.trim()
        when {
            markdownDividerLineRegex.matches(line) -> {
                flushParagraph()
                segmentStart = lineStart
                addSegment(AssistantTextSegment.Divider)
            }

            line.isBlank() -> {
                flushParagraph()
            }

            else -> {
                if (paragraph.isNotEmpty()) {
                    paragraph.appendLine()
                } else {
                    segmentStart = lineStart
                }
                paragraph.append(rawLine)
            }
        }
    }
    if (codeFence != null) {
        flushCodeBlock()
    } else {
        flushParagraph()
    }

    if (overflow) {
        // The last bubble keeps the original Markdown, including separators and fenced blocks.
        segments[maxSegments - 1] = AssistantTextSegment.Paragraph(substring(finalBubbleStart))
    }
    return segments.ifEmpty { listOf(AssistantTextSegment.Paragraph(this)) }
}

private fun formatVoiceCallDuration(totalSeconds: Int): String {
    val seconds = totalSeconds.coerceAtLeast(0)
    return if (seconds >= 3600) {
        "%d:%02d:%02d".format(seconds / 3600, (seconds % 3600) / 60, seconds % 60)
    } else {
        "%02d:%02d".format(seconds / 60, seconds % 60)
    }
}
