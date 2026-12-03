package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import me.rerere.rikkahub.utils.NotificationConfig
import me.rerere.rikkahub.utils.NotificationUtil
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.ui.activity.HeartbeatIncomingCallActivity
import me.rerere.rikkahub.utils.cancelNotification
import org.koin.core.context.GlobalContext

internal const val EXTRA_ANSWER_HEARTBEAT_CALL = "answerHeartbeatCall"
internal const val EXTRA_ANSWER_HEARTBEAT_TOKEN = "answerHeartbeatToken"
internal const val HEARTBEAT_CALL_CHANNEL_ID = "assistant_incoming_calls"
private const val EXTRA_HEARTBEAT_INVITATION_ID = "heartbeatInvitationId"

object VoiceCallNotifications {
    private const val NOTIFICATION_ID_BASE = 30_000
    private const val HEARTBEAT_NOTIFICATION_ID = 54_000
    @Volatile
    private var lastPresentedLockScreenInviteId: String? = null

    internal fun markHeartbeatLockScreenPresented(invitationId: String) {
        lastPresentedLockScreenInviteId = invitationId
    }

    fun showHeartbeat(context: Context, invitation: VoiceCallInviteDeadline) {
        val caller = invitation.heartbeatCaller ?: return
        val token = invitation.notificationAnswerToken ?: return
        val remaining = invitation.remainingMillis(System.currentTimeMillis())
        if (remaining == 0L || !NotificationUtil.hasNotificationPermission(context)) return
        val manager = NotificationManagerCompat.from(context)
        val answer = PendingIntent.getActivity(
            context,
            0,
            Intent(context, RouteActivity::class.java)
                .setData(Uri.parse("rikkahub://heartbeat-call/answer/${Uri.encode(invitation.id)}"))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_ANSWER_HEARTBEAT_CALL, invitation.id)
                .putExtra(EXTRA_ANSWER_HEARTBEAT_TOKEN, token),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val decline = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, HeartbeatVoiceCallDeclineReceiver::class.java)
                .setData(Uri.parse("rikkahub://heartbeat-call/decline/${Uri.encode(invitation.id)}"))
                .putExtra(EXTRA_HEARTBEAT_INVITATION_ID, invitation.id),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, RouteActivity::class.java)
                .setData(Uri.parse("rikkahub://heartbeat-call/open/${Uri.encode(invitation.id)}"))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, HEARTBEAT_CALL_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(context.getString(R.string.notification_voice_call_title, caller.name))
            .setContentText(caller.reason.ifBlank { context.getString(R.string.notification_voice_call_default_reason) })
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(remaining)
        try {
            manager.createNotificationChannel(
                NotificationChannel(
                    HEARTBEAT_CALL_CHANNEL_ID,
                    context.getString(R.string.notification_voice_call_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { enableVibration(true) }
            )
            if (lastPresentedLockScreenInviteId != invitation.id) {
                val fullScreen = PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, HeartbeatIncomingCallActivity::class.java)
                        .setData(Uri.parse("rikkahub://heartbeat-call/ring/${Uri.encode(invitation.id)}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(EXTRA_ANSWER_HEARTBEAT_CALL, invitation.id)
                        .putExtra(EXTRA_ANSWER_HEARTBEAT_TOKEN, token),
                    PendingIntent.FLAG_IMMUTABLE,
                )
                notification.setFullScreenIntent(fullScreen, true)
                // A declined full-screen permission can remove the intent before Android validates CallStyle.
                if (Build.VERSION.SDK_INT < 34 || manager.canUseFullScreenIntent()) {
                    notification.setStyle(NotificationCompat.CallStyle.forIncomingCall(
                        Person.Builder().setName(caller.name).build(), decline, answer,
                    ))
                } else {
                    notification
                        .addAction(0, context.getString(R.string.heartbeat_voice_call_decline), decline)
                        .addAction(0, context.getString(R.string.heartbeat_voice_call_answer), answer)
                }
                try {
                    manager.notify(invitation.id, HEARTBEAT_NOTIFICATION_ID, notification.build())
                    return
                } catch (error: RuntimeException) {
                    if (error !is IllegalArgumentException && error !is SecurityException) throw error
                    Log.w("VoiceCallFlow", "heartbeat full-screen notification rejected error=${error::class.simpleName}")
                }
            }
            notification.setFullScreenIntent(null, false).setStyle(null).clearActions()
                .addAction(0, context.getString(R.string.heartbeat_voice_call_decline), decline)
                .addAction(0, context.getString(R.string.heartbeat_voice_call_answer), answer)
            manager.notify(invitation.id, HEARTBEAT_NOTIFICATION_ID, notification.build())
        } catch (error: RuntimeException) {
            if (error !is IllegalArgumentException && error !is SecurityException) throw error
            Log.w("VoiceCallFlow", "heartbeat notification rejected error=${error::class.simpleName}")
        }
    }

    fun cancelHeartbeat(context: Context, invitationId: String) {
        NotificationManagerCompat.from(context).cancel(invitationId, HEARTBEAT_NOTIFICATION_ID)
    }

    fun show(
        context: Context,
        conversationId: String,
        senderName: String,
        reasonPayload: String,
        channelId: String = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
        toolCallId: String? = null,
    ) {
        val invitation = VoiceCallInviteDeadlines.begin(context, conversationId, toolCallId)
        val reason = runCatching {
            Json.parseToJsonElement(reasonPayload)
                .jsonObject["reason"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.trim()
        }.getOrNull().orEmpty().ifBlank {
            context.getString(R.string.notification_voice_call_default_reason)
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            conversationId.hashCode(),
            Intent(context, RouteActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("conversationId", conversationId)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notificationConfig = NotificationConfig().apply {
            title = context.getString(R.string.notification_voice_call_title, senderName)
            content = reason
            autoCancel = true
            useDefaults = true
            category = NotificationCompat.CATEGORY_CALL
            useBigTextStyle = true
            this.contentIntent = contentIntent
        }
        if (NotificationUtil.hasNotificationPermission(context)) {
            NotificationManagerCompat.from(context).notify(notificationId(conversationId),
                NotificationUtil.buildNotification(context, channelId, notificationConfig)
                    .setTimeoutAfter(invitation.remainingMillis(System.currentTimeMillis()).coerceAtLeast(1))
                    .build())
        }
    }

    fun cancel(context: Context, conversationId: String) {
        context.cancelNotification(notificationId(conversationId))
    }

    private fun notificationId(conversationId: String): Int =
        NOTIFICATION_ID_BASE + (conversationId.hashCode() and 0x7fff)
}

class HeartbeatVoiceCallDeclineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val id = intent?.getStringExtra(EXTRA_HEARTBEAT_INVITATION_ID) ?: return
        val pending = goAsync()
        try {
            val delivery = GlobalContext.getOrNull()?.get<ChatService>()?.declineHeartbeatVoiceCall(id)
            if (delivery == null) pending.finish() else delivery.invokeOnCompletion { pending.finish() }
        } catch (error: Exception) {
            pending.finish()
            Log.w("VoiceCallFlow", "decline receipt deferred id=$id error=${error::class.simpleName}")
        }
    }
}
