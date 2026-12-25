package me.rerere.rikkahub.ui.components.ai

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.dokar.sonner.ToastType
import me.rerere.rikkahub.data.voice.UserVoiceRecorder
import me.rerere.rikkahub.data.voice.UserVoiceStopResult
import me.rerere.rikkahub.ui.context.LocalToaster
import java.io.File
import kotlin.time.Duration.Companion.seconds

@Composable
internal fun VoiceHoldToTalkBar(
    enabled: Boolean,
    onRecorded: (File) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val density = LocalDensity.current
    val cancelThresholdPx = remember(density) { with(density) { 72.dp.toPx() } }
    val recorder = remember(context) { UserVoiceRecorder(context.applicationContext) }
    val recState by recorder.state.collectAsState()
    var cancelPending by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            toaster.show("需要麦克风权限才能发送语音条", duration = 3.seconds, type = ToastType.Error)
        }
    }

    DisposableEffect(recorder) {
        onDispose { recorder.dispose() }
    }

    val containerColor = when {
        !recState.isRecording -> MaterialTheme.colorScheme.surfaceContainerHigh
        cancelPending -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.primaryContainer
    }
    val contentColor = when {
        !recState.isRecording -> MaterialTheme.colorScheme.onSurface
        cancelPending -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onPrimaryContainer
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(16.dp))
            .pointerInput(enabled, cancelThresholdPx) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val granted = ContextCompat.checkSelfPermission(
                        context, Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        return@awaitEachGesture
                    }
                    cancelPending = false
                    var cancelledByDrag = false
                    var autoStopped = false
                    val started = recorder.start { result ->
                        autoStopped = true
                        onRecorded(result.file)
                    }
                    if (started.isFailure) {
                        toaster.show("无法启动录音，请检查麦克风", duration = 3.seconds, type = ToastType.Error)
                        return@awaitEachGesture
                    }
                    val startY = down.position.y
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            cancelledByDrag = (startY - change.position.y) >= cancelThresholdPx
                            cancelPending = cancelledByDrag
                            change.consume()
                        }
                    } finally {
                        cancelPending = false
                        if (!autoStopped) {
                            when (val result = recorder.stop(cancel = cancelledByDrag)) {
                                is UserVoiceStopResult.Recorded -> onRecorded(result.file)
                                UserVoiceStopResult.TooShort -> toaster.show(
                                    "说话时间太短", duration = 2.seconds, type = ToastType.Normal
                                )
                                UserVoiceStopResult.Cancelled -> Unit
                                is UserVoiceStopResult.Error -> toaster.show(
                                    result.message, duration = 3.seconds, type = ToastType.Error
                                )
                            }
                        }
                    }
                }
            },
        color = containerColor,
        shape = RoundedCornerShape(16.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (recState.isRecording) {
                val seconds = (recState.durationMs / 1000L).coerceAtLeast(0L)
                val barCount = 5
                Row(
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(end = 10.dp),
                ) {
                    repeat(barCount) { idx ->
                        val activeHeight = (6 + (recState.amplitude * 16f * ((idx % 3) + 1) / 3f)).dp
                        Box(
                            modifier = Modifier
                                .size(width = 3.dp, height = activeHeight)
                                .background(contentColor.copy(alpha = 0.85f), RoundedCornerShape(2.dp))
                        )
                    }
                }
                Text(
                    text = if (cancelPending) "松开取消" else "正在录音 ${seconds}s · 上滑取消",
                    style = MaterialTheme.typography.bodyMedium,
                    color = contentColor,
                )
            } else {
                Text(
                    text = "按住 说话",
                    style = MaterialTheme.typography.bodyMedium,
                    color = contentColor,
                )
            }
        }
    }
}
