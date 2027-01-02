package me.rerere.rikkahub.ui.components.ai

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.CompressionContextBudget
import java.util.Locale
import kotlin.math.roundToInt

private val notifiedUnknownCompressionModels = mutableSetOf<String>()

@Composable
internal fun CompressionProgressButton(
    budget: CompressionContextBudget,
    usedTokens: Long,
    triggerTokens: Int,
    onClick: () -> Unit,
    isSettingsReady: Boolean = true,
) {
    val context = LocalContext.current
    val unknownMessage = stringResource(R.string.compression_context_unknown_toast)
    LaunchedEffect(isSettingsReady, budget.targetKey, budget.showUnknownHintBadge) {
        if (!isSettingsReady || !budget.showUnknownHintBadge || budget.targetKey == "chat:unavailable") {
            return@LaunchedEffect
        }
        if (notifiedUnknownCompressionModels.add(budget.targetKey)) {
            Toast.makeText(context, unknownMessage, Toast.LENGTH_SHORT).show()
        }
    }
    val fraction = (usedTokens.toDouble() / triggerTokens.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
    val color = when {
        fraction >= 0.9f -> MaterialTheme.colorScheme.error
        fraction >= 0.7f -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val description = stringResource(R.string.chat_page_compress_context)
    val progressDescription = stringResource(
        R.string.compression_context_usage,
        formatCompressionTokens(usedTokens), exactCompressionK(triggerTokens) + "k",
        compressionUsagePercent(usedTokens, triggerTokens),
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(32.dp).clip(CircleShape).clickable(onClick = onClick).semantics {
            contentDescription = description
            stateDescription = progressDescription
        },
    ) {
        CircularProgressIndicator(
            progress = { fraction },
            strokeWidth = 2.5.dp,
            color = color,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        if (isSettingsReady && budget.showUnknownHintBadge) {
            Text("?", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.tertiary)
        }
    }
}

internal fun formatCompressionTokens(tokens: Long): String = if (tokens >= 1000) {
    String.format(Locale.getDefault(), "%.1fk", tokens / 1000.0)
} else tokens.toString()

internal fun compressionUsagePercent(usedTokens: Long, triggerTokens: Int): Int =
    if (usedTokens >= triggerTokens) 100
    else (usedTokens.toDouble() / triggerTokens.coerceAtLeast(1) * 100).roundToInt().coerceIn(0, 99)
