package me.rerere.rikkahub.service

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import me.rerere.rikkahub.utils.NotificationUtil

/** Operates under the invitation lock so switching presenters never restarts the ring. */
internal object HeartbeatIncomingCallVibration {
    private var activeInviteId: String? = null
    private var activeVibrator: Vibrator? = null

    fun update(context: Context, invitation: VoiceCallInviteDeadline, foreground: Boolean) {
        val channel = context.getSystemService(NotificationManager::class.java)
            ?.getNotificationChannel(HEARTBEAT_CALL_CHANNEL_ID)
        if ((!foreground && !NotificationUtil.hasNotificationPermission(context)) ||
            (channel != null && (channel.importance == NotificationManager.IMPORTANCE_NONE || !channel.shouldVibrate())) ||
            context.getSystemService(AudioManager::class.java)?.ringerMode == AudioManager.RINGER_MODE_SILENT
        ) {
            stop(invitation.id)
            return
        }
        if (activeInviteId == invitation.id) return
        stop()

        val pattern = heartbeatRingWaveform(invitation.remainingMillis(System.currentTimeMillis()))
        if (pattern.isEmpty()) return
        val vibrator = context.incomingHeartbeatVibrator()?.takeIf { it.hasVibrator() } ?: return
        try {
            val effect = VibrationEffect.createWaveform(pattern, -1)
            if (Build.VERSION.SDK_INT >= 33) {
                vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_RINGTONE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
            }
            activeInviteId = invitation.id
            activeVibrator = vibrator
        } catch (error: SecurityException) {
            Log.w("VoiceCallFlow", "heartbeat vibration rejected error=${error::class.simpleName}")
        }
    }

    fun stop(invitationId: String? = null) {
        if (invitationId != null && activeInviteId != invitationId) return
        activeVibrator?.cancel()
        activeVibrator = null
        activeInviteId = null
    }
}

@Suppress("DEPRECATION")
private fun Context.incomingHeartbeatVibrator(): Vibrator? =
    if (Build.VERSION.SDK_INT >= 31) {
        getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

internal fun heartbeatRingWaveform(remainingMillis: Long): LongArray {
    if (remainingMillis <= 0L) return longArrayOf()
    // Use a finite pulse train so it ends on time even if Android defers the expiry alarm.
    var remaining = remainingMillis.coerceAtMost(HEARTBEAT_VOICE_CALL_INVITE_TIMEOUT_MILLIS)
    return buildList {
        add(0L)
        while (remaining > 0L) {
            val duration = minOf(remaining, if (size % 2 == 1) 450L else 650L)
            add(duration)
            remaining -= duration
        }
    }.toLongArray()
}
