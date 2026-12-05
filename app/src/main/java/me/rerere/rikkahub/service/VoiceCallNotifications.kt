package me.rerere.rikkahub.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.rerere.rikkahub.utils.NotificationConfig
import me.rerere.rikkahub.utils.NotificationUtil
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.ui.activity.HeartbeatLockScreenCallActivity
import me.rerere.rikkahub.utils.cancelNotification
import org.koin.core.context.GlobalContext

internal const val EXTRA_ANSWER_HEARTBEAT_CALL = "answerHeartbeatCall"
internal const val EXTRA_ANSWER_HEARTBEAT_TOKEN = "answerHeartbeatToken"
internal const val HEARTBEAT_CALL_CHANNEL_ID = "assistant_incoming_calls_v2"
internal const val HEARTBEAT_RINGING_SERVICE_NOTIFICATION_ID = 64_000
internal const val HEARTBEAT_ALERT_NOTIFICATION_ID = 64_001
private const val EXTRA_HEARTBEAT_INVITATION_ID = "heartbeatInvitationId"

internal data class HeartbeatAlertPost(val fullScreenPostedAt: Long?, val vibrationMillis: Long)

object VoiceCallNotifications {
    private const val NOTIFICATION_ID_BASE = 30_000
    private const val LEGACY_HEARTBEAT_NOTIFICATION_ID = 54_000
    private const val LEGACY_HEARTBEAT_CHANNEL_ID = "assistant_incoming_calls"
    private const val ANSWER_REQUEST_CODE = 101
    private const val DECLINE_REQUEST_CODE = 102
    private const val OPEN_REQUEST_CODE = 103
    private const val LOCK_SCREEN_REQUEST_CODE = 104
    private const val HEARTBEAT_PENDING_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    fun showHeartbeat(context: Context, invitation: VoiceCallInviteDeadline) {
        HeartbeatCallRingingService.start(context, invitation)
    }

    internal fun ensureHeartbeatChannel(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (manager.getNotificationChannel(LEGACY_HEARTBEAT_CHANNEL_ID) != null) {
            manager.deleteNotificationChannel(LEGACY_HEARTBEAT_CHANNEL_ID)
        }
        manager.createNotificationChannel(
            NotificationChannel(
                HEARTBEAT_CALL_CHANNEL_ID,
                context.getString(R.string.notification_voice_call_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                vibrationPattern = longArrayOf(0L, 450L, 650L, 450L, 650L)
                enableVibration(true)
            },
        )
        val channel = manager.getNotificationChannel(HEARTBEAT_CALL_CHANNEL_ID) ?: return false
        return NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    internal fun canUseFullScreenIntent(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            runCatching { context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() }
                .getOrNull() == true

    internal fun buildFullScreenIntentSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${context.packageName}"))

    internal fun heartbeatAnswerIntent(context: Context, invitation: VoiceCallInviteDeadline): Intent? {
        val token = invitation.notificationAnswerToken?.takeIf(String::isNotBlank) ?: return null
        return Intent(context, RouteActivity::class.java)
            .setData(heartbeatUri("answer", invitation.id))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_ANSWER_HEARTBEAT_CALL, invitation.id)
            .putExtra(EXTRA_ANSWER_HEARTBEAT_TOKEN, token)
    }

    internal fun buildHeartbeatRingingServiceNotification(context: Context): Notification =
        NotificationCompat.Builder(context, CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(context.getString(R.string.app_name))
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .build()

    internal fun postHeartbeatAlert(
        context: Context,
        invitation: VoiceCallInviteDeadline,
        quiet: Boolean,
        requestFullScreen: Boolean,
    ): HeartbeatAlertPost? = try {
        postHeartbeatAlertInternal(context, invitation, quiet, requestFullScreen)
    } catch (error: RuntimeException) {
        Log.w("VoiceCallFlow", "heartbeat alert rejected error=${error::class.simpleName}")
        null
    }

    private fun postHeartbeatAlertInternal(
        context: Context,
        invitation: VoiceCallInviteDeadline,
        quiet: Boolean,
        requestFullScreen: Boolean,
    ): HeartbeatAlertPost? {
        val caller = invitation.heartbeatCaller ?: return null
        val answerIntent = heartbeatAnswerIntent(context, invitation) ?: return null
        val remaining = invitation.remainingMillis(System.currentTimeMillis())
        if (remaining == 0L || invitation.status != "pending") return null
        val notificationsAllowed = ensureHeartbeatChannel(context)
        if (!notificationsAllowed) return null
        val useFullScreen = requestFullScreen && canUseFullScreenIntent(context) &&
            VoiceCallInviteDeadlines.claimHeartbeatFullScreen(context, invitation.id)
        val answer = PendingIntent.getActivity(
            context, ANSWER_REQUEST_CODE, answerIntent, HEARTBEAT_PENDING_FLAGS,
        )
        val decline = PendingIntent.getBroadcast(
            context,
            DECLINE_REQUEST_CODE,
            Intent(context, HeartbeatVoiceCallDeclineReceiver::class.java)
                .setData(heartbeatUri("decline", invitation.id))
                .putExtra(EXTRA_HEARTBEAT_INVITATION_ID, invitation.id),
            HEARTBEAT_PENDING_FLAGS,
        )
        val open = PendingIntent.getActivity(
            context,
            OPEN_REQUEST_CODE,
            Intent(context, RouteActivity::class.java)
                .setData(heartbeatUri("open", invitation.id))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            HEARTBEAT_PENDING_FLAGS,
        )
        val channel = if (quiet) CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID else HEARTBEAT_CALL_CHANNEL_ID
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(context.getString(R.string.notification_voice_call_title, caller.name))
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(if (quiet) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(remaining)
            .addAction(0, context.getString(R.string.heartbeat_voice_call_decline), decline)
            .addAction(0, context.getString(R.string.heartbeat_voice_call_answer), answer)
        if (quiet) notification.setSilent(true)
        val fullScreenPostedAt = if (useFullScreen) SystemClock.elapsedRealtime() else null
        if (fullScreenPostedAt != null) {
            val lockScreen = PendingIntent.getActivity(
                context,
                LOCK_SCREEN_REQUEST_CODE,
                Intent(context, HeartbeatLockScreenCallActivity::class.java)
                    .setData(heartbeatUri("ring", invitation.id))
                    .putExtra(HeartbeatLockScreenCallActivity.EXTRA_LOCKED_RING_AT, fullScreenPostedAt)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                HEARTBEAT_PENDING_FLAGS,
            )
            notification.setFullScreenIntent(lockScreen, true)
        }
        val manager = NotificationManagerCompat.from(context)
        val fullScreenPosted = if (useFullScreen) {
            try {
                manager.notify(invitation.id, HEARTBEAT_ALERT_NOTIFICATION_ID, notification.build())
                true
            } catch (error: RuntimeException) {
                Log.w("VoiceCallFlow", "heartbeat full-screen alert rejected error=${error::class.simpleName}")
                notification.setFullScreenIntent(null, true)
                manager.notify(invitation.id, HEARTBEAT_ALERT_NOTIFICATION_ID, notification.build())
                false
            }
        } else {
            manager.notify(invitation.id, HEARTBEAT_ALERT_NOTIFICATION_ID, notification.build())
            false
        }
        Log.i("VoiceCallFlow", "heartbeat alert posted quiet=$quiet fullScreen=$fullScreenPosted")
        val vibrationChannel = context.getSystemService(NotificationManager::class.java)
            ?.getNotificationChannel(channel)
            ?.takeIf { !quiet && it.shouldVibrate() }
        val vibrationMillis = vibrationChannel?.let { (it.vibrationPattern?.sum() ?: 500L).coerceIn(0, 3_500L) } ?: 0L
        return HeartbeatAlertPost(fullScreenPostedAt.takeIf { fullScreenPosted }, vibrationMillis)
    }

    private fun heartbeatUri(action: String, id: String): Uri =
        Uri.parse("rikkahub://heartbeat-call/$action/${Uri.encode(id)}")

    fun cancelHeartbeat(context: Context, invitationId: String) {
        HeartbeatCallRingingService.stop(invitationId)
        cancelHeartbeatAlert(context, invitationId)
    }

    internal fun cancelHeartbeatAlert(context: Context, invitationId: String) {
        runCatching {
            val manager = NotificationManagerCompat.from(context)
            manager.cancel(invitationId, HEARTBEAT_ALERT_NOTIFICATION_ID)
            manager.cancel(invitationId, LEGACY_HEARTBEAT_NOTIFICATION_ID)
        }.onFailure { error ->
            Log.w("VoiceCallFlow", "heartbeat alert cancellation rejected error=${error::class.simpleName}")
        }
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
