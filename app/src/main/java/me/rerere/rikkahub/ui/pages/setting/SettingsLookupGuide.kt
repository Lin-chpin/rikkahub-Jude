package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import kotlinx.coroutines.delay

internal fun shouldShowLookupGuide(firstInstall: Long, updated: Long, resolved: Boolean) =
    !resolved && updated > firstInstall

@Composable
internal fun SettingsLookupDemo() {
    val sample = stringResource(R.string.speech_tab_asr)
    var length by remember(sample) { mutableIntStateOf(0) }
    LaunchedEffect(sample) {
        val scale = coroutineContext[androidx.compose.ui.MotionDurationScale]?.scaleFactor ?: 1f
        if (scale <= 0f) length = sample.length
        else for (n in 1..sample.length) {
            delay((1200L / sample.length * scale).toLong())
            length = n
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.lookup_help))
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(stringResource(R.string.settings), Modifier.weight(1f))
            Icon(HugeIcons.Search01, null)
        }
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Text(sample.take(length), Modifier.fillMaxWidth().padding(12.dp))
        }
        androidx.compose.animation.AnimatedVisibility(length == sample.length) {
            Text(sample + " · " + stringResource(R.string.setting_page_tts_service))
        }
    }
}
