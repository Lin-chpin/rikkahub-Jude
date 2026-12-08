package me.rerere.rikkahub.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import me.rerere.rikkahub.ui.activity.HeartbeatLockScreenCallActivity

class HeartbeatCallRingingService : Service() {
    private var activePresentation: Presentation? = null
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runningInstance.set(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val presentation = requestedPresentation.get()?.takeIf {
            intent?.getLongExtra(EXTRA_PRESENTATION_SEQUENCE, 0) == it.sequence
        }
        val started = presentation?.let {
            VoiceCallInviteDeadlines.withBackgroundHeartbeatInvitation(this, it.invitationId) { invite ->
                requestedPresentation.get() === it && promote(invite, it)
            }
        } == true
        if (!started) {
            // A queued foreground-service start must be acknowledged even when its invitation has ended.
            if (activePresentation == null) promoteForeground()
            stopRinging(startId)
        }
        return START_NOT_STICKY
    }

    private fun promote(invite: VoiceCallInviteDeadline, presentation: Presentation): Boolean {
        if (!promoteForeground()) {
            showFallback(this, presentation)
            return false
        }
        activePresentation = presentation
        showPresentation(applicationContext, invite, presentation, postForeground = ::postForegroundNotification)
        return true
    }

    private fun promoteForeground(): Boolean = try {
        val notification: Notification = VoiceCallNotifications.buildHeartbeatRingingServiceNotification(this)
        postForegroundNotification(notification)
        true
    } catch (error: RuntimeException) {
        Log.w(TAG, "heartbeat ringing promotion rejected error=${error::class.simpleName}")
        false
    }

    private fun postForegroundNotification(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this, HEARTBEAT_RINGING_SERVICE_NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(HEARTBEAT_RINGING_SERVICE_NOTIFICATION_ID, notification)
        }
    }

    private fun stopRinging(startId: Int) {
        // A newer queued start must be allowed to present before stopping the service.
        if (!stopSelfResult(startId)) return
        activePresentation?.let(::closePresentation)
        activePresentation = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }.onFailure { error ->
            Log.w(TAG, "heartbeat ringing stop rejected error=${error::class.simpleName}")
        }
    }

    override fun onDestroy() {
        runningInstance.compareAndSet(this, null)
        activePresentation?.let {
            requestedPresentation.compareAndSet(it, null)
            closePresentation(it)
        }
        activePresentation = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "VoiceCallFlow"
        private const val EXTRA_PRESENTATION_SEQUENCE = "heartbeatRingingPresentationSequence"
        private val nextPresentationSequence = AtomicLong()
        private val requestedPresentation = AtomicReference<Presentation?>()
        private val runningInstance = AtomicReference<HeartbeatCallRingingService?>()
        private val mainHandler = Handler(Looper.getMainLooper())
        private var currentAlert: HeartbeatCallAlert? = null
        private var lastWakeAttemptId: String? = null

        internal fun start(context: Context, invitation: VoiceCallInviteDeadline) {
            VoiceCallInviteDeadlines.withBackgroundHeartbeatInvitation(context, invitation.id) { invite ->
                if (requestedPresentation.get()?.invitationId == invite.id) return@withBackgroundHeartbeatInvitation
                val presentation = Presentation(invite.id, nextPresentationSequence.incrementAndGet())
                requestedPresentation.set(presentation)
                try {
                    val started = context.startForegroundService(
                        Intent(context, HeartbeatCallRingingService::class.java)
                            .putExtra(EXTRA_PRESENTATION_SEQUENCE, presentation.sequence),
                    )
                    if (started == null) showFallback(context, presentation)
                } catch (error: RuntimeException) {
                    Log.w(TAG, "heartbeat ringing service start rejected error=${error::class.simpleName}")
                    showFallback(context, presentation)
                }
            }
        }

        internal fun stop(invitationId: String) {
            val presentation = requestedPresentation.getAndUpdate {
                if (it?.invitationId == invitationId) null else it
            }?.takeIf { it.invitationId == invitationId } ?: return
            mainHandler.post {
                closePresentation(presentation)
                val service = runningInstance.get()
                if (service?.activePresentation === presentation) service.stopRinging(service.lastStartId)
            }
        }

        internal fun refreshAfterLockScreen(invitationId: String) {
            mainHandler.post {
                currentAlert?.takeIf { it.presentation.invitationId == invitationId }?.lockScreenClosed()
            }
        }

        private fun showFallback(context: Context, presentation: Presentation) {
            val app = context.applicationContext
            mainHandler.post {
                VoiceCallInviteDeadlines.withBackgroundHeartbeatInvitation(app, presentation.invitationId) { invite ->
                    if (requestedPresentation.get() === presentation) showPresentation(app, invite, presentation)
                }
            }
        }

        private fun showPresentation(
            context: Context,
            invite: VoiceCallInviteDeadline,
            presentation: Presentation,
            postForeground: ((Notification) -> Unit)? = null,
        ) {
            currentAlert?.close()
            currentAlert = HeartbeatCallAlert(
                context, invite, presentation,
                postForeground = postForeground,
                isCurrent = { requestedPresentation.get() === presentation },
                onTimeout = {
                    VoiceCallInviteDeadlines.expire(context, invite.id)
                    closePresentation(presentation)
                },
                allowWake = {
                    if (lastWakeAttemptId == invite.id) false else {
                        lastWakeAttemptId = invite.id
                        true
                    }
                },
            )
        }

        private fun closePresentation(presentation: Presentation) {
            val alert = currentAlert?.takeIf { it.presentation === presentation } ?: return
            currentAlert = null
            alert.close()
        }
    }
}

private class Presentation(val invitationId: String, val sequence: Long)

private class HeartbeatCallAlert(
    private val context: Context,
    initialInvite: VoiceCallInviteDeadline,
    val presentation: Presentation,
    private val postForeground: ((Notification) -> Unit)?,
    private val isCurrent: () -> Boolean,
    private val onTimeout: () -> Unit,
    private val allowWake: () -> Boolean,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val invitationId = initialInvite.id
    private var isQuiet: Boolean? = null
    private var hasFullScreenIntent = false
    private var fullScreenLaunchUntil = 0L
    private var channelVibrationEndsAt = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private val unlockPoll = object : Runnable {
        override fun run() {
            withCurrentInvite { invite ->
                if (isUnlockedAndInteractive(context)) refresh(invite)
                else scheduleUnlockCheck()
            }
        }
    }
    private val resumeVibration = Runnable {
        withCurrentInvite { HeartbeatIncomingCallVibration.update(context, it, foreground = false) }
    }
    private val refreshAfterFullScreenLaunch = Runnable { withCurrentInvite { refresh(it) } }
    private val wakeIfStillDark = Runnable {
        withCurrentInvite {
            if (context.getSystemService(PowerManager::class.java)?.isInteractive == false && allowWake()) {
                wakeLock = wakeForIncomingCall(context, it)
            }
        }
    }
    private val receiver = listenForScreenEvents(context) { action ->
        if (action == Intent.ACTION_SCREEN_ON) handler.removeCallbacks(wakeIfStillDark)
        withCurrentInvite { refresh(it, restartVibration = action == Intent.ACTION_SCREEN_OFF) }
    }

    init {
        refresh(initialInvite, initial = true)
        handler.postDelayed({ onTimeout() }, initialInvite.remainingMillis(System.currentTimeMillis()))
    }

    private fun withCurrentInvite(action: (VoiceCallInviteDeadline) -> Unit) {
        VoiceCallInviteDeadlines.withBackgroundHeartbeatInvitation(context, invitationId) {
            if (isCurrent()) action(it)
        }
    }

    private fun refresh(invite: VoiceCallInviteDeadline, initial: Boolean = false, restartVibration: Boolean = false) {
        val interactive = context.getSystemService(PowerManager::class.java)?.isInteractive == true
        val locked = !interactive || context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
        // A screen-on broadcast can arrive before the system starts its full-screen Activity.
        val lockScreenOwnsPresentation = HeartbeatLockScreenCallActivity.presentingInvitationId == invitationId ||
            SystemClock.elapsedRealtime() < fullScreenLaunchUntil
        if (locked || lockScreenOwnsPresentation) HeartbeatIncomingCallBannerWindow.hide(invitationId)
        val allowOverlay = !locked && !lockScreenOwnsPresentation
        val quiet = allowOverlay && HeartbeatIncomingCallBannerWindow.show(context, invite) {
            withCurrentInvite { refresh(it) }
        }
        handler.removeCallbacks(unlockPoll)
        if (!quiet && android.provider.Settings.canDrawOverlays(context)) scheduleUnlockCheck()
        if (isQuiet != quiet || (allowOverlay && hasFullScreenIntent)) {
            val channelChange = isQuiet != null && isQuiet != quiet
            if (channelChange) VoiceCallNotifications.cancelHeartbeatAlert(context, invitationId)
            val startsChannelVibration = !quiet && (isQuiet == null || channelChange)
            if (startsChannelVibration) HeartbeatIncomingCallVibration.stop(invitationId)
            val alert = VoiceCallNotifications.postHeartbeatAlert(context, invite, quiet, initial && locked, postForeground)
            if (alert != null) {
                isQuiet = quiet
                hasFullScreenIntent = alert.fullScreenPostedAt != null
                alert.fullScreenPostedAt?.let { postedAt ->
                    fullScreenLaunchUntil = postedAt + HeartbeatLockScreenCallActivity.LOCKED_PRESENTATION_LAUNCH_WINDOW_MS
                    handler.postDelayed(
                        refreshAfterFullScreenLaunch,
                        (fullScreenLaunchUntil - SystemClock.elapsedRealtime()).coerceAtLeast(0L),
                    )
                }
            } else if (channelChange) {
                isQuiet = null
                hasFullScreenIntent = false
            }
            if (startsChannelVibration) {
                channelVibrationEndsAt = SystemClock.elapsedRealtime() + (alert?.vibrationMillis ?: 0L)
            }
        }
        if (initial && !interactive) {
            if (hasFullScreenIntent) {
                // Some devices accept the notification without actually waking the display.
                handler.postDelayed(wakeIfStillDark, 1_000L)
            } else {
                wakeIfStillDark.run()
            }
        }
        handler.removeCallbacks(resumeVibration)
        val delay = channelVibrationEndsAt - SystemClock.elapsedRealtime()
        if (delay > 0L) {
            // Let the user's notification channel finish its pulse before our ringtone waveform starts.
            handler.postDelayed(resumeVibration, delay)
        } else {
            HeartbeatIncomingCallVibration.update(context, invite, foreground = false, restart = restartVibration)
        }
    }

    private fun scheduleUnlockCheck() {
        handler.postDelayed(unlockPoll, UNLOCK_CHECK_INTERVAL_MILLIS)
    }

    fun lockScreenClosed() {
        fullScreenLaunchUntil = 0L
        handler.removeCallbacks(refreshAfterFullScreenLaunch)
        withCurrentInvite { refresh(it) }
    }

    fun close() {
        handler.removeCallbacksAndMessages(null)
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        wakeLock?.let { runCatching { if (it.isHeld) it.release() } }
        HeartbeatIncomingCallBannerWindow.hide(invitationId)
        VoiceCallNotifications.cancelHeartbeatAlert(context, invitationId)
    }
}

private const val UNLOCK_CHECK_INTERVAL_MILLIS = 300L

private fun listenForScreenEvents(context: Context, onScreenEvent: (String?) -> Unit): BroadcastReceiver? {
    val filter = IntentFilter().apply {
        addAction(Intent.ACTION_SCREEN_OFF)
        addAction(Intent.ACTION_SCREEN_ON)
        addAction(Intent.ACTION_USER_PRESENT)
    }
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action?.let(filter::hasAction) == true) onScreenEvent(intent.action)
        }
    }
    return try {
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        receiver
    } catch (error: RuntimeException) {
        Log.w("VoiceCallFlow", "heartbeat screen listener rejected error=${error::class.simpleName}")
        null
    }
}

@Suppress("DEPRECATION")
private fun wakeForIncomingCall(context: Context, invite: VoiceCallInviteDeadline): PowerManager.WakeLock? {
    val power = context.getSystemService(PowerManager::class.java) ?: return null
    if (power.isInteractive) return null
    val duration = invite.remainingMillis(System.currentTimeMillis()).coerceAtMost(5_000L)
    if (duration == 0L) return null
    return try {
        power.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "${context.packageName}:HeartbeatCallRinging",
        ).apply {
            setReferenceCounted(false)
            acquire(duration)
        }
    } catch (error: RuntimeException) {
        Log.w("VoiceCallFlow", "heartbeat screen wake rejected error=${error::class.simpleName}")
        null
    }
}
