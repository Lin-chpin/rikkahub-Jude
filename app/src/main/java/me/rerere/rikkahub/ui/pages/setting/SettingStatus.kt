package me.rerere.rikkahub.ui.pages.setting

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById

internal data class SettingSummary(
    val model: String,
    val providers: String,
    val search: String,
    val speech: String,
    val mcp: String,
)

internal fun <T> selectedServiceName(items: List<T>, index: Int, name: (T) -> String): String? =
    items.getOrNull(index)?.let(name)?.takeIf { it.isNotBlank() }

@Composable
internal fun rememberSettingSummary(settings: Settings): SettingSummary {
    if (settings.init) {
        val loading = stringResource(R.string.status_loading)
        return SettingSummary(loading, loading, loading, loading, loading)
    }
    val model = remember(settings.providers, settings.chatModelId) {
        settings.findModelById(settings.chatModelId)?.let { it.displayName.ifBlank { it.modelId } }
    }
    val none = stringResource(R.string.status_unselected)
    val selected = stringResource(R.string.status_selected)
    val empty = stringResource(R.string.status_empty)
    val tts = settings.ttsProviders.any { it.id == settings.selectedTTSProviderId }
    val asr = settings.asrProviders.any { it.id == settings.selectedASRProviderId }
    return SettingSummary(
        model = model?.takeIf { it.isNotBlank() } ?: none,
        providers = if (settings.providers.isEmpty()) empty else
            stringResource(R.string.status_enabled_count, settings.providers.count { it.enabled }),
        search = selectedServiceName(settings.searchServices, settings.searchServiceSelected) { it.displayName }
            ?: if (settings.searchServices.isEmpty()) empty else none,
        speech = stringResource(R.string.status_speech, if (tts) selected else none, if (asr) selected else none),
        mcp = if (settings.mcpServers.isEmpty()) empty else
            stringResource(R.string.status_enabled_count, settings.mcpServers.count { it.commonOptions.enable }),
    )
}

@Composable
internal fun SettingSummaryLine(label: Int, value: String) {
    val title = stringResource(label)
    val style = MaterialTheme.typography.bodySmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 228.dp || LocalDensity.current.fontScale > 1.15f) {
            Column {
                Text(title)
                Text(value, style = style, color = color)
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(title, Modifier.weight(1f))
                Text(value, Modifier.weight(1f), style = style, color = color, textAlign = TextAlign.End)
            }
        }
    }
}

@Composable
internal fun CopySettingDiagnostic(diagnostic: String) {
    val context = LocalContext.current
    TextButton(onClick = {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Diagnostic", diagnostic))
    }) {
        Text(stringResource(R.string.copy))
    }
}

// A provider may catch cancellation and return it as a failure or even a late success.
internal suspend fun <T> runSettingsTest(request: suspend () -> Result<T>): Result<T> {
    val response = try {
        request()
    } catch (error: Exception) {
        Result.failure(error)
    }
    currentCoroutineContext().ensureActive()
    return response
}
