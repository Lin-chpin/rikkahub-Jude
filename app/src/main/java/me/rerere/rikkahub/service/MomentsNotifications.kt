package me.rerere.rikkahub.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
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

class MomentsNotifications(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    fun createChannels() {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(context.getString(R.string.notification_channel_moments_replies))
                .build(),
        )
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
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    @SuppressLint("MissingPermission")
    internal fun publish(interactions: List<MomentsInteraction>, shouldNotify: (MomentsInteraction) -> Boolean) {
        if (interactions.isEmpty() || !manager.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        for ((scopeId, events) in interactions.filter(shouldNotify).groupBy { it.scopeId }) {
            val event = events.last()
            val notificationId = NOTIFICATION_ID_BASE + scopeId.hashCode()
            runCatching {
                val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.small_icon)
                    .setContentTitle(event.assistantName)
                    .setContentText(interactionText(event.type, events.size))
                    .setContentIntent(openMomentsIntent(event, notificationId))
                    .setAutoCancel(true)
                    .build()
                manager.notify(scopeId.toString(), notificationId, notification)
            }.onFailure {
                Log.w(TAG, "Could not notify for Moments replies (${it.javaClass.simpleName})")
            }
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

    private fun openMomentsIntent(interaction: MomentsInteraction, notificationId: Int): PendingIntent {
        val intent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = Uri.Builder().scheme("rikkahub").authority("moments")
                .appendPath(interaction.scopeId.toString()).build()
            interaction.conversationId?.let { putExtra("conversationId", it.toString()) }
            putExtra(EXTRA_OPEN_MOMENTS, true)
            putExtra(EXTRA_MOMENTS_SCOPE_ID, interaction.scopeId.toString())
        }
        return PendingIntent.getActivity(
            context, notificationId, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private companion object {
        const val TAG = "MomentsNotifications"
        const val CHANNEL_ID = "moments_replies"
        const val PROCESSING_CHANNEL_ID = "moments_processing"
        const val NOTIFICATION_ID_BASE = 47200
    }
}
