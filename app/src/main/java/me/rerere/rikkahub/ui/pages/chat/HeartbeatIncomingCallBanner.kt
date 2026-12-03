package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.service.VoiceCallInviteDeadline
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.context.LocalSettings
import kotlin.uuid.Uuid

@Composable
internal fun HeartbeatIncomingCallBanner(
    invitation: VoiceCallInviteDeadline,
    onAnswer: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
    showReason: Boolean = true,
    answerEnabled: Boolean = true,
) {
    val caller = invitation.heartbeatCaller ?: return
    val settings = LocalSettings.current
    val avatar = Uuid.parseOrNull(caller.assistantId)?.let { settings.getAssistantById(it)?.avatar }
    Surface(
        modifier = modifier.statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)
            .widthIn(max = 480.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 6.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UIAvatar(name = caller.name, value = avatar ?: Avatar.Dummy, avatarSize = 40.dp)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.notification_voice_call_title, caller.name),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (showReason && caller.reason.isNotBlank()) {
                        Text(caller.reason, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Row(
                modifier = Modifier.align(Alignment.End),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onDecline) { Text(stringResource(R.string.heartbeat_voice_call_decline)) }
                Button(onClick = onAnswer, enabled = answerEnabled) {
                    Text(stringResource(R.string.heartbeat_voice_call_answer))
                }
            }
        }
    }
}
