package me.rerere.rikkahub.service

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import me.rerere.rikkahub.ui.activity.HeartbeatLockScreenCallActivity
import org.koin.android.ext.android.get

internal class HeartbeatCallForegroundObserver(
    private val application: Application,
) : Application.ActivityLifecycleCallbacks {
    private val startedActivities = mutableSetOf<Activity>()
    private val handler = Handler(Looper.getMainLooper())
    private var foreground = false
    private val leaveForeground = Runnable {
        foreground = false
        VoiceCallInviteDeadlines.setHeartbeatForeground(application, false)?.let {
            application.get<ChatService>().recordHeartbeatVoiceCallOutcome(it)
        }
    }

    override fun onActivityStarted(activity: Activity) {
        // The lock-screen presenter is part of background ringing and must not cancel it.
        if (activity is HeartbeatLockScreenCallActivity) return
        startedActivities.add(activity)
        handler.removeCallbacks(leaveForeground)
        if (foreground) return
        foreground = true
        VoiceCallInviteDeadlines.setHeartbeatForeground(application, true)
        val receipts = VoiceCallInviteDeadlines.pendingReceipts(application)
        if (receipts.isNotEmpty()) {
            val chatService = application.get<ChatService>()
            receipts.forEach(chatService::recordHeartbeatVoiceCallOutcome)
        }
    }

    override fun onActivityStopped(activity: Activity) {
        if (startedActivities.remove(activity) && startedActivities.isEmpty()) {
            // Navigation and configuration changes briefly stop the last activity.
            handler.postDelayed(leaveForeground, 700L)
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
