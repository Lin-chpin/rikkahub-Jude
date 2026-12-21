package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.theme.LiquidGlassModalBottomSheet as ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.tts.provider.isSpeech26Model
import me.rerere.tts.provider.withVoiceWorldbook

@Composable
internal fun VoiceWorldbookField(
    setting: TTSProviderSetting,
    onValueChange: (TTSProviderSetting) -> Unit,
) {
    val enabled = setting !is TTSProviderSetting.MiniMax || !setting.isSpeech26Model()
    var editing by rememberSaveable(setting.id.toString()) { mutableStateOf(false) }

    Card(
        onClick = { editing = true },
        enabled = enabled,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.tts_voice_worldbook_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            val status = when {
                !enabled -> R.string.tts_voice_worldbook_disabled
                setting.voiceWorldbook.isBlank() -> R.string.tts_voice_worldbook_empty
                else -> R.string.tts_voice_worldbook_filled
            }
            Text(text = stringResource(status), style = MaterialTheme.typography.bodySmall)
            Icon(HugeIcons.Tools, contentDescription = null)
        }
    }
    if (!enabled) {
        Text(
            text = stringResource(R.string.tts_voice_worldbook_unsupported),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else if (editing) {
        VoiceWorldbookPromptEditor(
            prompt = setting.voiceWorldbook,
            onDismiss = { editing = false },
            onSave = {
                onValueChange(setting.withVoiceWorldbook(it))
                editing = false
            },
        )
    }
}

@Composable
private fun VoiceWorldbookPromptEditor(
    prompt: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var draft by rememberSaveable(prompt) { mutableStateOf(prompt) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        sheetGesturesEnabled = false,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().imePadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.tts_voice_worldbook_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text(stringResource(R.string.prompt_page_injection_content)) },
                placeholder = { Text(stringResource(R.string.tts_voice_worldbook_description)) },
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 420.dp),
                minLines = 8,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = {
                    scope.launch {
                        sheetState.hide()
                        onDismiss()
                    }
                }) {
                    Text(stringResource(R.string.prompt_page_cancel))
                }
                TextButton(onClick = {
                    scope.launch {
                        sheetState.hide()
                        onSave(draft)
                    }
                }) {
                    Text(stringResource(R.string.prompt_page_confirm))
                }
            }
        }
    }
}
