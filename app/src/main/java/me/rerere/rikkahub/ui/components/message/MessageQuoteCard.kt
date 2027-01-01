package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.ui.pages.chat.formatImessageTimeDivider
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.LocalLiquidGlass

@Composable
fun MessageQuotePreviewBar(quote: MessageQuote, assistantName: String, onCancel: () -> Unit) {
    if (quote.image != null) {
        ImageQuoteCard(quote, assistantName, MessageRole.USER, "", onCancel)
        return
    }
    val cancel = stringResource(R.string.quote_cancel)
    MessageBubbleSurface(
        modifier = Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        applyLiquidGlass = LocalLiquidGlass.current.enabled,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            QuoteSummary(quote, quoteTitle(quote, assistantName), Modifier.weight(1f))
            IconButton(onClick = onCancel, modifier = Modifier.semantics { contentDescription = cancel }) {
                Text("\u00d7", style = MaterialTheme.typography.titleLarge)
            }
        }
    }
}

@Composable
internal fun MessageQuoteCard(
    quote: MessageQuote,
    assistantName: String,
    sender: MessageRole,
    userNickname: String,
    onLocateQuote: ((MessageQuote) -> Unit)?,
) {
    if (quote.image != null) {
        ImageQuoteCard(quote, assistantName, sender, userNickname)
        return
    }
    var expanded by remember(quote) { mutableStateOf(false) }
    val title = quoteTitle(quote, assistantName, sender, userNickname)
    MessageBubbleSurface(
        modifier = Modifier.widthIn(max = 300.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        applyLiquidGlass = LocalLiquidGlass.current.enabled,
        onClick = { expanded = true },
    ) {
        QuoteSummary(quote, title)
    }
    if (expanded) {
        AlertDialog(
            onDismissRequest = { expanded = false },
            title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                SelectionContainer(Modifier.verticalScroll(rememberScrollState())) {
                    Text(quote.bodySnapshot)
                }
            },
            confirmButton = {
                if (quote.sourceNodeId != null && quote.sourceMessageId != null && onLocateQuote != null) {
                    TextButton(onClick = {
                        expanded = false
                        onLocateQuote(quote)
                    }) {
                        Text(stringResource(R.string.quote_locate))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { expanded = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun ImageQuoteCard(
    quote: MessageQuote,
    assistantName: String,
    sender: MessageRole,
    userNickname: String,
    onCancel: (() -> Unit)? = null,
) {
    val session = LocalImageQuoteSession.current
    val row = LocalImageQuoteRow.current
    val image = quote.image ?: return
    val source = rememberImageSource(quote)
    val draft = onCancel != null
    val missing = source != null && source.file == null
    val name = quoteSourceName(
        quote.sourceRole, sender, assistantName, userNickname,
        stringResource(R.string.quote_self), stringResource(R.string.quote_user),
        stringResource(R.string.setting_page_assistant),
    )
    val timestamp = remember(quote.sourceCreatedAt) {
        quote.sourceCreatedAt?.let { value ->
            runCatching {
                formatImessageTimeDivider(LocalDateTime.parse(value), Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()))
            }.getOrNull()
        }
    }
    val title = listOfNotNull(name, timestamp).joinToString(" · ")
    val label = buildList {
        add(stringResource(if (draft) R.string.image_quote_draft else R.string.image_quote_photo))
        if (image.ordinal > 1 || (source?.group?.size ?: 0) > 1) {
            add(stringResource(R.string.image_quote_ordinal, image.ordinal))
        }
        if (!draft && session != null) add(stringResource(R.string.image_quote_locate))
    }.joinToString(" · ")
    var review by remember(quote) { mutableStateOf(false) }
    val locate = { session?.pendingJump?.value = quote }
    if (!draft && sender == MessageRole.ASSISTANT && image.reviewed) {
        Text(
            stringResource(R.string.image_quote_reviewed) + "  ›",
            Modifier.clickable { review = true }.padding(vertical = 8.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (review) {
        AlertDialog(
            onDismissRequest = { review = false },
            title = { Text(stringResource(R.string.image_quote_review_title)) },
            text = { Text(title + "\n" + stringResource(R.string.image_quote_review_detail)) },
            confirmButton = {
                if (!missing && session != null) TextButton(onClick = { review = false; locate() }) {
                    Text(stringResource(R.string.image_quote_locate))
                }
            },
            dismissButton = {
                TextButton(onClick = { review = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
    val canReattach = missing && session?.enabled == true && row?.enabled != false
    fun reattach() {
        if (session == null) return
        val question = row?.let { session.conversation.imageQuestion(it.sourceId) }.orEmpty()
        session.onReattach(quote, question)
    }
    MessageBubbleSurface(
        modifier = if (draft) Modifier.fillMaxWidth() else Modifier.width(252.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        applyLiquidGlass = LocalLiquidGlass.current.enabled,
    ) {
        Row(Modifier.padding(start = 9.dp, top = 7.dp, bottom = 7.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(46.dp).clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable(enabled = source?.file != null) {
                        if (source != null) session?.openPreview?.invoke(ImagePreviewRequest(source.group, quote))
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (source?.file != null) AsyncImage(
                    model = source.file,
                    contentDescription = stringResource(R.string.image_quote_view),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                ) else if (missing) Icon(HugeIcons.Cancel01, stringResource(R.string.image_quote_unavailable))
            }
            Column(
                Modifier.weight(1f)
                    .clickable(enabled = source?.file != null || canReattach) {
                        if (missing) reattach() else locate()
                    }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(title, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when {
                        missing -> stringResource(R.string.image_quote_unavailable)
                        source == null -> stringResource(R.string.image_quote_loading)
                        else -> label
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (missing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            if (onCancel != null) {
                IconButton(onClick = onCancel) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.quote_cancel))
                }
            } else if (source?.file != null) {
                IconButton(onClick = locate, modifier = Modifier.semantics {
                    contentDescription = label
                }) { Text("↩", style = MaterialTheme.typography.titleLarge) }
            }
        }
    }
    if (canReattach) {
        TextButton(onClick = ::reattach) { Text(stringResource(R.string.image_quote_reattach)) }
    }
}

internal fun quoteSourceName(
    source: MessageRole?,
    sender: MessageRole,
    assistantName: String,
    userNickname: String,
    self: String,
    user: String,
    assistant: String,
): String = when (source) {
    MessageRole.USER -> if (sender == MessageRole.USER) self else userNickname.trim().ifBlank { user }
    MessageRole.ASSISTANT -> assistantName.trim().ifBlank { assistant }
    else -> ""
}

@Composable
private fun quoteTitle(
    quote: MessageQuote,
    assistantName: String,
    sender: MessageRole = MessageRole.USER,
    userNickname: String = "",
): String {
    val name = quoteSourceName(
        quote.sourceRole, sender, assistantName, userNickname,
        stringResource(R.string.quote_self), stringResource(R.string.quote_user),
        stringResource(R.string.setting_page_assistant),
    )
    return stringResource(R.string.quote_title, name).trim()
}

@Composable
private fun QuoteSummary(quote: MessageQuote, title: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            quote.excerpt ?: quote.bodySnapshot,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
