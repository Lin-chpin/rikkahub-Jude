package me.rerere.rikkahub.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import me.rerere.rikkahub.EXTRA_MOMENTS_SCOPE_ID
import me.rerere.rikkahub.EXTRA_OPEN_MOMENTS
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import kotlin.uuid.Uuid

data class MomentsPostTarget(
    val scopeId: Uuid,
    val conversationId: Uuid?,
    val assistantName: String,
)

class MomentsNotifications(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    fun createChannels() {
        // Android preserves the alert settings of existing channels, so create the replacement first.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_moments_replies),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(true)
            },
        )
        manager.deleteNotificationChannel("moments_replies")
        manager.deleteNotificationChannel("moments_replies_v2")
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(PROCESSING_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(context.getString(R.string.notification_channel_moments_processing))
                .setShowBadge(false)
                .build(),
        )
    }

    internal fun processingNotification(): Notification =
        NotificationCompat.Builder(context, PROCESSING_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(context.getString(R.string.notification_moments_processing))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setGroup(PROCESSING_CHANNEL_ID)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    internal fun publishPost(target: MomentsPostTarget) {
        publishNotification(
            scopeId = target.scopeId,
            conversationId = target.conversationId,
            assistantName = target.assistantName,
            tag = "post:${target.scopeId}",
            content = { context.getString(R.string.notification_moments_posted) },
        )
    }

    internal fun publish(interactions: List<MomentsInteraction>, shouldNotify: (MomentsInteraction) -> Boolean) {
        for ((scopeId, events) in interactions.filter(shouldNotify).groupBy { it.scopeId }) {
            val event = events.last()
            publishNotification(
                scopeId = scopeId,
                conversationId = event.conversationId,
                assistantName = event.assistantName,
                tag = scopeId.toString(),
                content = { interactionText(event.type, events.size) },
            )
        }
    }

    private fun notificationsAllowed(): Boolean =
        manager.areNotificationsEnabled() && (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            )

    @SuppressLint("MissingPermission")
    private fun publishNotification(
        scopeId: Uuid,
        conversationId: Uuid?,
        assistantName: String,
        tag: String,
        content: () -> String,
    ) {
        runCatching {
            if (!notificationsAllowed()) {
                Log.i(TAG, "Notification blocked by app permission or settings")
                return
            }
            if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) {
                Log.i(TAG, "Notification blocked by channel settings")
                return
            }
            val notificationId = NOTIFICATION_ID_BASE + scopeId.hashCode()
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.small_icon)
                .setContentTitle(assistantName.ifBlank { context.getString(R.string.app_name) })
                .setContentText(content())
                .setContentIntent(openMomentsIntent(scopeId, conversationId, tag, notificationId))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_SOCIAL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setOnlyAlertOnce(false)
                .build()
            // The tag and ID already replace earlier notifications for this scope.
            manager.notify(tag, notificationId, notification)
            val filter = context.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter
            Log.i(TAG, "Submitted post=${tag.startsWith("post:")} interruptionFilter=$filter")
        }.onFailure {
            Log.w(TAG, "Could not send Moments notification (${it.javaClass.simpleName})")
        }
    }

    private fun interactionText(type: MomentsInteractionType, count: Int): String {
        if (count > 1) {
            return context.resources.getQuantityString(R.plurals.notification_moments_interactions, count, count)
        }
        return context.getString(
            when (type) {
                MomentsInteractionType.LIKED_AND_COMMENTED -> R.string.notification_moments_liked_and_commented
                MomentsInteractionType.COMMENTED -> R.string.notification_moments_commented
                MomentsInteractionType.LIKED -> R.string.notification_moments_liked
                MomentsInteractionType.REPLIED_TO_COMMENT -> R.string.notification_moments_replied_to_comment
            },
        )
    }

    private fun openMomentsIntent(
        scopeId: Uuid,
        conversationId: Uuid?,
        tag: String,
        notificationId: Int,
    ): PendingIntent {
        val intent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = Uri.Builder().scheme("rikkahub").authority("moments")
                .appendPath(tag).build()
            conversationId?.let { putExtra("conversationId", it.toString()) }
            putExtra(EXTRA_OPEN_MOMENTS, true)
            putExtra(EXTRA_MOMENTS_SCOPE_ID, scopeId.toString())
        }
        return PendingIntent.getActivity(
            context, notificationId, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private companion object {
        const val TAG = "MomentsNotifications"
        const val CHANNEL_ID = "moments_replies_v3"
        const val PROCESSING_CHANNEL_ID = "moments_processing"
        const val NOTIFICATION_ID_BASE = 47200
    }
}
