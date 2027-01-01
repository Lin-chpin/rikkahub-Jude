package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.mcp.mcpTaskReplySource
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.ui.components.richtext.LocalMarkdownSearchTarget
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.LocalChatFontFamily
import me.rerere.rikkahub.ui.theme.LocalLiquidGlass
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

private const val RECENT_COUNT = 3
private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")
private val dateFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm")

internal fun pollingTimeLabel(time: LocalDateTime, latest: LocalDateTime): String =
    time.toJavaLocalDateTime().format(if (time.date == latest.date) clockFormat else dateFormat)

internal fun List<MessageNode>.visiblePollingReplies(expanded: Boolean) =
    if (expanded) this else takeLast(RECENT_COUNT)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun McpReplyBubble(
    nodes: List<MessageNode>,
    assistant: Assistant?,
    model: Model?,
    targetId: Uuid?,
    onQuote: ((MessageNode) -> Unit)?,
    onOpenLedger: ((String) -> Unit)?,
    detail: @Composable (MessageNode, () -> Unit) -> Unit,
) {
    val last = nodes.last().currentMessage
    val task = last.mcpTaskReplySource() ?: return
    val style = LocalSettings.current.displaySetting
    val imessage = assistant?.imessageChatStyle == true
    var expanded by rememberSaveable(nodes.first().id.toString()) { mutableStateOf(false) }
    var selectedId by remember { mutableStateOf<Uuid?>(null) }
    val target = if (targetId == null) -1 else nodes.indexOfFirst { it.id == targetId }
    val earlier = nodes.size - RECENT_COUNT
    val scroll = rememberLazyListState()
    val shown = nodes.visiblePollingReplies(expanded)
    LaunchedEffect(targetId, target) {
        if (target in 0 until earlier) expanded = true
    }
    // Wait for the expanded data set before targeting a previously folded message.
    LaunchedEffect(expanded, last.id, targetId) {
        val index = target - (nodes.size - shown.size)
        if (index >= 0) scroll.scrollToItem(index)
        else if (!expanded && target < 0) scroll.scrollToItem(0)
    }
    val font = LocalChatFontFamily.current ?: rememberChatFontFamily(style)
    val bodyStyle = LocalTextStyle.current.let {
        it.copy(fontFamily = font, fontSize = it.fontSize * style.fontSizeRatio, lineHeight = it.lineHeight * style.fontSizeRatio)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!imessage) ChatMessageAssistantAvatar(last, false, model, assistant)
        val content: @Composable () -> Unit = {
            Column {
                if (earlier > 0) {
                    Text(
                        if (expanded) stringResource(R.string.mcp_reply_collapse) + "  ⌃"
                        else stringResource(R.string.mcp_reply_expand, earlier) + "  ⌄",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable(role = Role.Button) { expanded = !expanded }
                            .padding(vertical = 10.dp),
                    )
                }
                // Bound the inner list so opening a long session only composes the visible replies.
                LazyColumn(Modifier.heightIn(max = 420.dp), state = scroll) {
                    itemsIndexed(shown, key = { _, item -> item.id.toString() }) { index, item ->
                        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        val selected = item.id == targetId
                        val message = item.currentMessage
                        val lorebooks = LocalSettings.current.lorebooks
                        val body = remember(message, assistant, lorebooks) {
                            message.toText().replaceRegexes(assistant, AssistantAffectScope.ASSISTANT,
                                visual = true, lorebooks = lorebooks)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .background(if (selected) MaterialTheme.colorScheme.tertiaryContainer else Color.Transparent)
                                .combinedClickable(onClick = { selectedId = item.id }, onLongClick = { selectedId = item.id }),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.weight(1f).padding(vertical = 10.dp, horizontal = 2.dp)) {
                                val search = LocalMarkdownSearchTarget.current.takeIf { selected }
                                CompositionLocalProvider(LocalMarkdownSearchTarget provides search) {
                                    ProvideTextStyle(bodyStyle) { MarkdownBlock(content = body, onClickCitation = {}) }
                                }
                            }
                            Text(
                                pollingTimeLabel(message.createdAt, last.createdAt),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 6.dp),
                            )
                            if (onQuote != null) {
                                val label = stringResource(R.string.quote_reply)
                                IconButton(onClick = { onQuote(item) }, modifier = Modifier.semantics { contentDescription = label }) {
                                    Text("\u21a9", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
            }
        }
        if (imessage) {
            ImessageBubble(isUser = false, content = content)
        } else {
            MessageBubbleSurface(
                modifier = Modifier.fillMaxWidth(0.95f),
                containerColor = assistantMessageBubbleColor(),
                contentColor = MaterialTheme.colorScheme.onSurface,
                applyLiquidGlass = LocalLiquidGlass.current.enabled,
            ) { Box(Modifier.padding(start = 12.dp, end = 4.dp, top = 3.dp, bottom = 3.dp)) { content() } }
        }
        if (onOpenLedger != null) {
            val calls = remember(nodes) { nodes.sumOf { it.currentMessage.mcpTaskReplySource()?.toolCallCount ?: 0 } }
            Text(
                stringResource(R.string.mcp_task_reply_footer, calls),
                modifier = Modifier.clickable(role = Role.Button) { onOpenLedger(task.taskId) }.padding(6.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    selectedId?.let { id ->
        nodes.firstOrNull { it.id == id }?.let { source ->
            val close = { selectedId = null }
            ModalBottomSheet(onDismissRequest = close) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                    detail(source, close)
                }
            }
        }
    }
}
