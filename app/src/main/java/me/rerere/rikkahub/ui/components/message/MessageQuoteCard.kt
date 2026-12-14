package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.LocalLiquidGlass

@Composable
fun MessageQuotePreviewBar(quote: MessageQuote, assistantName: String, onCancel: () -> Unit) {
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
