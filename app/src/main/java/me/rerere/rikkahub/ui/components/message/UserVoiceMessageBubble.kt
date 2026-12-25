package me.rerere.rikkahub.ui.components.message

import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ProviderManager
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Pause
import me.rerere.hugeicons.stroke.Play
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.voice.AudioTranscriptCache
import me.rerere.rikkahub.data.voice.AudioTranscriptState
import me.rerere.rikkahub.data.voice.formatVoiceTranscriptForDisplay
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.LocalLiquidGlass
import me.rerere.rikkahub.ui.theme.liquidGlassChrome
import me.rerere.tts.model.PlaybackStatus
import okhttp3.OkHttpClient
import org.koin.compose.koinInject
import java.io.File
import kotlin.math.ceil

@Composable
internal fun UserVoiceMessageBubble(
    audioUrl: String,
    isUser: Boolean,
    imessageStyle: Boolean,
) {
    val context = LocalContext.current
    val settings = LocalSettings.current
    val liquidGlass = LocalLiquidGlass.current.enabled
    val providers: ProviderManager = koinInject()
    val httpClient: OkHttpClient = koinInject()
    val appScope: AppScope = koinInject()
    val transcriptStates by AudioTranscriptCache.states.collectAsState()
    val transcriptState = transcriptStates[audioUrl] ?: AudioTranscriptState.Idle

    var expanded by remember(audioUrl) { mutableStateOf(false) }
    var isPlaying by remember(audioUrl) { mutableStateOf(false) }
    var isPaused by remember(audioUrl) { mutableStateOf(false) }
    var progress by remember(audioUrl) { mutableFloatStateOf(0f) }
    var durationMs by remember(audioUrl) { mutableStateOf(0L) }
    var player by remember(audioUrl) { mutableStateOf<MediaPlayer?>(null) }

    LaunchedEffect(audioUrl) {
        withContext(Dispatchers.IO) {
            AudioTranscriptCache.preload(context, audioUrl)
            val file = audioUrl.takeIf { it.startsWith("file://") }?.toUri()?.path?.let(::File)
            if (file != null && file.isFile) {
                val ms = runCatching {
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(file.absolutePath)
                        mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    } finally {
                        runCatching { mmr.release() }
                    }
                }.getOrDefault(0L)
                if (ms > 0L) durationMs = ms
            }
        }
    }

    LaunchedEffect(isPlaying, player) {
        while (isActive && isPlaying) {
            val mp = player
            if (mp != null) {
                val dur = runCatching { mp.duration }.getOrDefault(0)
                val pos = runCatching { mp.currentPosition }.getOrDefault(0)
                if (dur > 0) progress = (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            }
            delay(80L)
        }
    }

    DisposableEffect(audioUrl) {
        onDispose {
            runCatching { player?.stop() }
            runCatching { player?.release() }
            player = null
        }
    }

    fun startOrTogglePlayback() {
        val existing = player
        if (isPlaying && existing != null) {
            runCatching { existing.pause() }
            isPlaying = false
            isPaused = true
            return
        }
        if (isPaused && existing != null) {
            runCatching { existing.start() }
            isPlaying = true
            isPaused = false
            return
        }
        val file = audioUrl.takeIf { it.startsWith("file://") }?.toUri()?.path?.let(::File) ?: return
        if (!file.isFile) return
        runCatching { existing?.release() }
        val mp = MediaPlayer()
        runCatching {
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener {
                isPlaying = false
                isPaused = false
                progress = 1f
            }
            mp.setOnErrorListener { _, _, _ ->
                isPlaying = false
                isPaused = false
                true
            }
            mp.prepare()
            if (durationMs <= 0L) durationMs = mp.duration.toLong().coerceAtLeast(0L)
            progress = 0f
            mp.start()
            player = mp
            isPlaying = true
            isPaused = false
        }.onFailure {
            runCatching { mp.release() }
            player = null
            isPlaying = false
            isPaused = false
        }
    }

    fun requestTranscribe() {
        expanded = true
        AudioTranscriptCache.enqueue(
            context = context,
            uriString = audioUrl,
            settings = settings,
            assistant = settings.assistants.firstOrNull { it.id == settings.assistantId },
            providers = providers,
            httpClient = httpClient,
            appScope = appScope,
        )
    }

    val durationSeconds = if (durationMs > 0L) ceil(durationMs / 1000.0).toInt().coerceAtLeast(1) else 0
    val playbackStatus = when {
        isPlaying -> PlaybackStatus.Playing
        isPaused -> PlaybackStatus.Paused
        progress >= 1f -> PlaybackStatus.Ended
        else -> PlaybackStatus.Idle
    }

    val bubbleContent: @Composable () -> Unit = {
        val bubbleContentColor = LocalContentColor.current
        Column(
            modifier = Modifier
                .widthIn(min = 180.dp, max = 260.dp)
                .let { if (imessageStyle) it else it.padding(horizontal = 12.dp, vertical = 8.dp) }
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(
                    onClick = ::startOrTogglePlayback,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = if (isPlaying) HugeIcons.Pause else HugeIcons.Play,
                        contentDescription = if (isPlaying) "暂停" else "播放",
                        modifier = Modifier.size(19.dp),
                        tint = bubbleContentColor,
                    )
                }
                ChatVoiceWaveform(
                    playbackStatus = playbackStatus,
                    progress = progress,
                    modifier = Modifier.weight(1f),
                    playedColorOverride = if (isUser && imessageStyle) bubbleContentColor else null,
                    unplayedColorOverride = if (isUser && imessageStyle) bubbleContentColor.copy(alpha = 0.35f) else null,
                )
                if (durationSeconds > 0) {
                    Text(
                        text = "${durationSeconds}s",
                        style = MaterialTheme.typography.labelMedium,
                        color = bubbleContentColor.copy(alpha = 0.85f),
                    )
                }
                IconButton(
                    onClick = {
                        when (transcriptState) {
                            is AudioTranscriptState.Idle -> requestTranscribe()
                            is AudioTranscriptState.Failed -> requestTranscribe()
                            else -> expanded = !expanded
                        }
                    },
                    modifier = Modifier.size(30.dp),
                ) {
                    if (transcriptState is AudioTranscriptState.Pending) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = bubbleContentColor,
                        )
                    } else {
                        Text(
                            text = "文",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (expanded) bubbleContentColor
                            else bubbleContentColor.copy(alpha = 0.85f),
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                    Spacer(Modifier.height(2.dp))
                    when (val state = transcriptState) {
                        AudioTranscriptState.Idle -> Text(
                            text = "暂无转写文本",
                            style = MaterialTheme.typography.bodySmall,
                            color = bubbleContentColor.copy(alpha = 0.78f),
                        )
                        AudioTranscriptState.WaitingForAi -> Text(
                            text = "等待 AI 回复听感...",
                            style = MaterialTheme.typography.bodySmall,
                            color = bubbleContentColor.copy(alpha = 0.78f),
                        )
                        AudioTranscriptState.Pending -> Text(
                            text = "转写中...",
                            style = MaterialTheme.typography.bodySmall,
                            color = bubbleContentColor.copy(alpha = 0.78f),
                        )
                        is AudioTranscriptState.Ready -> Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val formatted = remember(state.text) { formatVoiceTranscriptForDisplay(state.text) }
                            if (!formatted.listeningSense.isNullOrBlank()) {
                                Text(
                                    text = formatted.listeningSense,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontStyle = FontStyle.Italic,
                                    color = bubbleContentColor.copy(alpha = 0.72f),
                                )
                            }
                            if (formatted.spokenText.isNotBlank()) {
                                Text(
                                    text = formatted.spokenText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = bubbleContentColor,
                                )
                            }
                            val sourceLabel = when {
                                state.source == "inline_model" || state.source.startsWith("model:") -> "AI 原声听感"
                                state.source.startsWith("asr:") -> "ASR 识别"
                                else -> null
                            }
                            if (sourceLabel != null) {
                                Text(
                                    text = sourceLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = bubbleContentColor.copy(alpha = 0.62f),
                                )
                            }
                        }
                        is AudioTranscriptState.Failed -> Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = state.reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isUser && imessageStyle) bubbleContentColor else MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = ::requestTranscribe) {
                                Text("重试", color = bubbleContentColor)
                            }
                        }
                    }
                }
            }
        }
    }

    if (imessageStyle) {
        ImessageBubble(isUser = isUser, hasTail = true, content = bubbleContent)
    } else {
        val bubbleShape = RoundedCornerShape(18.dp)
        Surface(
            modifier = if (liquidGlass) Modifier.liquidGlassChrome(bubbleShape) else Modifier,
            shape = bubbleShape,
            color = if (liquidGlass) Color.Transparent
            else if (isUser) MaterialTheme.colorScheme.secondaryContainer
            else assistantMessageBubbleColor(),
            contentColor = if (isUser && !liquidGlass) MaterialTheme.colorScheme.onSecondaryContainer
            else MaterialTheme.colorScheme.onSurface,
            content = bubbleContent,
        )
    }
}
