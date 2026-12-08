package me.rerere.rikkahub.ui.activity

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.HeartbeatCallRingingService
import me.rerere.rikkahub.service.VoiceCallInviteDeadline
import me.rerere.rikkahub.service.VoiceCallInviteDeadlines
import me.rerere.rikkahub.service.VoiceCallNotifications
import me.rerere.rikkahub.service.heartbeatCallCard
import me.rerere.rikkahub.service.heartbeatCallDp
import me.rerere.rikkahub.service.isUnlockedAndInteractive
import org.koin.android.ext.android.inject

class HeartbeatLockScreenCallActivity : ComponentActivity() {
    private val chatService: ChatService by inject()
    private var invitationId: String? = null
    private var unlockRequest: Any? = null
    private var observer: Job? = null
    private var expiry: Job? = null
    private var screenReceiverRegistered = false
    private var presentedWhileUnlocked = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> closePresentation()
                Intent.ACTION_USER_PRESENT -> if (unlockRequest == null && !presentedWhileUnlocked) closePresentation()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!present(intent, restoredWhileUnlocked = savedInstanceState?.getBoolean(STATE_UNLOCKED_PRESENTATION) == true)) return
        showOverKeyguard()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = closePresentation()
        })
        try {
            ContextCompat.registerReceiver(this, screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }, ContextCompat.RECEIVER_EXPORTED)
            screenReceiverRegistered = true
        } catch (error: RuntimeException) {
            Log.w(TAG, "heartbeat lock-screen receiver registration rejected error=${error::class.simpleName}")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        present(intent, restoredWhileUnlocked = false)
    }

    override fun onStart() {
        super.onStart()
        if (!isFinishing) presentingInvitationId = invitationId
    }

    override fun onStop() {
        super.onStop()
        val id = invitationId ?: return
        if (!isChangingConfigurations && presentingInvitationId == id) clearRingingPresentation(id)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_UNLOCKED_PRESENTATION, presentedWhileUnlocked)
    }

    override fun onDestroy() {
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
                .onFailure { Log.w(TAG, "heartbeat lock-screen receiver removal rejected error=${it::class.simpleName}") }
            screenReceiverRegistered = false
        }
        if (!isChangingConfigurations) clearRingingPresentation(invitationId ?: launchInvitationId(intent))
        super.onDestroy()
    }

    private fun clearRingingPresentation(id: String?) {
        if (id == null) return
        if (presentingInvitationId == id) presentingInvitationId = null
        HeartbeatCallRingingService.refreshAfterLockScreen(id)
    }

    private fun launchInvitationId(intent: Intent): String? {
        val route = intent.data
        return route?.pathSegments?.getOrNull(1)?.takeIf {
            route.scheme == "rikkahub" && route.host == "heartbeat-call" &&
                route.pathSegments.size == 2 && route.pathSegments.first() == "ring" && it.isNotBlank()
        }
    }

    private fun present(intent: Intent, restoredWhileUnlocked: Boolean): Boolean {
        val reservation = launchInvitationId(intent)
        val invitation = reservation?.let(::pendingInvitation)
        val unlocked = isUnlockedAndInteractive(this)
        val allowedAfterWake = unlocked && canPresentAfterWake(intent, restoredWhileUnlocked)
        if (invitation == null || (unlocked && !allowedAfterWake)) {
            Log.i(TAG, "heartbeat lock-screen presentation skipped pending=${invitation != null}")
            clearRingingPresentation(reservation)
            closePresentation()
            return false
        }
        if (invitationId == invitation.id) return true
        invitationId = invitation.id
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) presentingInvitationId = invitation.id
        unlockRequest = null
        presentedWhileUnlocked = allowedAfterWake
        render(invitation)
        observe(invitation)
        Log.i(TAG, "heartbeat lock-screen presentation ready")
        return true
    }

    private fun canPresentAfterWake(intent: Intent, restoredWhileUnlocked: Boolean): Boolean {
        val keyguard = getSystemService(KeyguardManager::class.java) ?: return false
        if (keyguard.isDeviceSecure) return false
        // With no device lock, Android can wake the display before this activity reaches onCreate.
        // Trust a fresh system notification launch so this wake is not treated as an unlocked launch.
        val postedAt = intent.getLongExtra(EXTRA_LOCKED_RING_AT, -1L)
        return restoredWhileUnlocked ||
            (postedAt >= 0L && SystemClock.elapsedRealtime() - postedAt in 0L..LOCKED_PRESENTATION_LAUNCH_WINDOW_MS)
    }

    private fun observe(invitation: VoiceCallInviteDeadline) {
        observer?.cancel()
        observer = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VoiceCallInviteDeadlines.heartbeatInvitation.collect {
                    // Process lifecycle restoration can emit null while the persisted invite is still valid.
                    if (pendingInvitation(invitation.id) == null) closePresentation()
                }
            }
        }
        expiry?.cancel()
        expiry = lifecycleScope.launch {
            delay(invitation.remainingMillis(System.currentTimeMillis()))
            if (invitationId == invitation.id) closePresentation()
        }
    }

    private fun pendingInvitation(id: String): VoiceCallInviteDeadline? =
        VoiceCallInviteDeadlines.forTool(this, id)?.takeIf {
            it.caller != null && !it.notificationAnswerToken.isNullOrBlank() &&
                it.effectiveStatus(System.currentTimeMillis()) == "pending" &&
                !VoiceCallInviteDeadlines.ownsHeartbeatAnswer(id)
        }

    private fun render(invitation: VoiceCallInviteDeadline) {
        val background = Color.rgb(13, 18, 28)
        val root = ScrollView(this).apply {
            setBackgroundColor(background)
            isFillViewport = true
            clipToPadding = false
        }
        val content = FrameLayout(this)
        val card = heartbeatCallCard(
            context = this,
            caller = invitation.caller?.name.orEmpty(),
            expanded = true,
            onDecline = {
                chatService.declineIncomingVoiceCall(invitation.id)
                closePresentation()
            },
            onAnswer = { requestAnswer(invitation.id) },
        )
        content.addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER
            marginStart = heartbeatCallDp(16)
            marginEnd = heartbeatCallDp(16)
        })
        root.addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top + heartbeatCallDp(12), safe.right, safe.bottom + heartbeatCallDp(12))
            insets
        }
        setContentView(root)
    }

    private fun requestAnswer(id: String) {
        if (unlockRequest != null || pendingInvitation(id) == null) return
        val keyguard = getSystemService(KeyguardManager::class.java) ?: return
        if (!keyguard.isKeyguardLocked) {
            openCall(id)
            return
        }
        // RouteActivity claims the invitation only after Android finishes unlocking.
        val attempt = Any()
        unlockRequest = attempt
        try {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    if (unlockRequest !== attempt) return
                    unlockRequest = null
                    openCall(id)
                }

                override fun onDismissCancelled() = resetUnlock(attempt)

                override fun onDismissError() = resetUnlock(attempt)
            })
        } catch (error: RuntimeException) {
            resetUnlock(attempt)
            Log.w(TAG, "heartbeat lock-screen unlock request rejected error=${error::class.simpleName}")
        }
    }

    private fun resetUnlock(attempt: Any) {
        if (unlockRequest !== attempt) return
        unlockRequest = null
    }

    private fun openCall(id: String) {
        if (isFinishing || isDestroyed || invitationId != id) return
        val invitation = pendingInvitation(id) ?: run {
            closePresentation()
            return
        }
        val intent = VoiceCallNotifications.heartbeatAnswerIntent(this, invitation) ?: return
        try {
            startActivity(intent)
            closePresentation()
        } catch (error: RuntimeException) {
            Log.w(TAG, "heartbeat lock-screen answer rejected error=${error::class.simpleName}")
        }
    }

    @Suppress("DEPRECATION")
    private fun showOverKeyguard() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
    }

    private fun closePresentation() {
        unlockRequest = null
        if (!isFinishing) finishAndRemoveTask()
    }

    companion object {
        const val EXTRA_LOCKED_RING_AT = "me.rerere.rikkahub.extra.HEARTBEAT_LOCKED_RING_AT"
        private const val TAG = "VoiceCallFlow"
        private const val STATE_UNLOCKED_PRESENTATION = "heartbeat_unlocked_presentation"
        internal const val LOCKED_PRESENTATION_LAUNCH_WINDOW_MS = 5_000L

        internal var presentingInvitationId: String? = null
            private set
    }
}
