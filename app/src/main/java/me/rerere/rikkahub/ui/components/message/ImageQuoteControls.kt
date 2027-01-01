package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.matchesImageDigest
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.chatImageFile
import me.rerere.rikkahub.data.model.chatImageQuotes
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import java.io.File
import kotlin.uuid.Uuid

internal class ImageQuoteSession(
    val conversation: Conversation,
    val refresh: Int,
    val loadHistory: suspend (Set<Uuid>) -> Conversation?,
    val pendingJump: MutableState<MessageQuote?>,
    val enabled: Boolean,
    val openPreview: (ImagePreviewRequest) -> Unit,
    val onSelect: (MessageQuote) -> Unit,
    val onContinue: (MessageQuote, String) -> Unit,
    val onReattach: (MessageQuote, String) -> Unit,
)

internal val LocalImageQuoteSession = compositionLocalOf<ImageQuoteSession?> { null }

internal data class ImagePreviewRequest(
    val group: List<MessageQuote>,
    val initial: MessageQuote,
)

internal fun Conversation.imageQuestion(rowId: Uuid): String {
    val end = messageNodes.indexOfFirst { it.id == rowId }
    if (end < 0) return ""
    val user = messageNodes.subList(0, end + 1).lastOrNull { it.currentMessage.role == MessageRole.USER } ?: return ""
    return user.currentMessage.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
}

internal data class ImageQuoteSource(val file: File?, val group: List<MessageQuote> = emptyList())

private fun Conversation.checkedImage(quote: MessageQuote, filesDir: File): File? =
    chatImageFile(quote, filesDir)?.takeIf { matchesImageDigest(it, quote) }

@Composable
internal fun rememberImageSource(quote: MessageQuote, includeGroup: Boolean = true): ImageQuoteSource? {
    val session = LocalImageQuoteSession.current ?: return ImageQuoteSource(null)
    val conversation = session.conversation
    val source = conversation.messageNodes.firstOrNull { it.id == quote.sourceNodeId }?.currentMessage
    val filesDir = LocalContext.current.filesDir
    // A new branch must hide the previous thumbnail immediately, before the next IO lookup.
    var resolved by remember(quote, conversation.id, source, session.refresh, includeGroup) {
        mutableStateOf<ImageQuoteSource?>(null)
    }
    LaunchedEffect(quote, conversation.id, source, session.refresh, includeGroup) {
        val history = if (quote.sourceConversationId == conversation.id && source == null &&
            conversation.hasUnloadedCompressedNodes && quote.sourceNodeId in conversation.compressedMessageNodeIds
        ) session.loadHistory(setOfNotNull(quote.sourceNodeId)) else conversation
        resolved = withContext(Dispatchers.IO) {
            val file = history?.checkedImage(quote, filesDir)
            if (history == null || file == null || !includeGroup) ImageQuoteSource(file) else {
                val group = history.chatImageQuotes(checkNotNull(quote.sourceMessageId)).map {
                    if (it.image?.fingerprint == quote.image?.fingerprint) quote else it
                }
                ImageQuoteSource(file, group)
            }
        }
    }
    return resolved
}

@Composable
internal fun ImageQuotePreview(request: ImagePreviewRequest, session: ImageQuoteSession, onDismiss: () -> Unit) {
    val filesDir = LocalContext.current.filesDir
    val conversation = session.conversation
    val ownerIds = remember(request) { request.group.mapNotNullTo(mutableSetOf()) { it.sourceNodeId } }
    val owners = remember(conversation.messageNodes, ownerIds) {
        conversation.messageNodes.filter { it.id in ownerIds }
    }
    var images by remember(request, conversation.id, owners, session.refresh) {
        mutableStateOf<List<Pair<MessageQuote, File>>?>(null)
    }
    LaunchedEffect(request, conversation.id, owners, session.refresh) {
        val history = if (conversation.hasUnloadedCompressedNodes &&
            ownerIds.any { it in conversation.compressedMessageNodeIds && owners.none { node -> node.id == it } }
        ) session.loadHistory(ownerIds) else conversation
        val entries = withContext(Dispatchers.IO) {
            request.group.mapNotNull { quote ->
                history?.checkedImage(quote, filesDir)?.let { quote to it }
            }
        }
        if (entries.none { it.first == request.initial }) onDismiss() else images = entries
    }
    val entries = images ?: return
    ImagePreviewDialog(
        images = entries.map { it.second.toURI().toString() },
        initialPage = entries.indexOfFirst { it.first == request.initial },
        quoteActionForPage = { page ->
            if (session.enabled) ({
                onDismiss()
                session.onSelect(entries[page].first)
            }) else null
        },
        onDismissRequest = onDismiss,
    )
}

@Composable
internal fun ChatImageChoices(choices: List<MessageQuote>) {
    val session = LocalImageQuoteSession.current ?: return
    val row = LocalImageQuoteRow.current ?: return
    val candidates = choices.filter { it.image != null }.take(3)
    if (candidates.isEmpty()) return
    Row(
        Modifier.widthIn(max = (150 * candidates.size).dp).fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        candidates.forEach { quote ->
            // An unbound search hit must not resolve to a file recreated at the same path.
            val source = if (quote.image?.contentDigest == null) ImageQuoteSource(null)
                else rememberImageSource(quote, includeGroup = false)
            val label = quote.excerpt?.takeIf { it.isNotBlank() }
                ?: stringResource(R.string.image_quote_ordinal, quote.image?.ordinal ?: 1)
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .clickable(enabled = session.enabled && row.enabled && source != null) {
                        val question = session.conversation.imageQuestion(row.sourceId)
                        if (source?.file == null) session.onReattach(quote, question)
                        else session.onContinue(quote, question)
                    },
            ) {
                Box(Modifier.fillMaxWidth().aspectRatio(1.3f), contentAlignment = Alignment.Center) {
                    if (source?.file != null) AsyncImage(
                        model = source.file, contentDescription = null,
                        modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop,
                    ) else if (source != null) Text(stringResource(R.string.image_quote_unavailable))
                }
                Text(
                    if (source != null && source.file == null) stringResource(R.string.image_quote_reattach) else label,
                    Modifier.padding(8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
