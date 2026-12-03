package me.rerere.rikkahub.ui.activity

import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.EXTRA_ANSWER_HEARTBEAT_CALL
import me.rerere.rikkahub.service.EXTRA_ANSWER_HEARTBEAT_TOKEN
import me.rerere.rikkahub.service.VoiceCallInviteDeadline
import me.rerere.rikkahub.service.VoiceCallInviteDeadlines
import me.rerere.rikkahub.service.VoiceCallNotifications
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.chat.HeartbeatIncomingCallBanner
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import org.koin.android.ext.android.inject

class HeartbeatIncomingCallActivity : ComponentActivity() {
    private val settingsStore by inject<SettingsStore>()
    private val chatService by inject<ChatService>()
    private var displayedInvitation by mutableStateOf<VoiceCallInviteDeadline?>(null)
    private var requestingUnlock by mutableStateOf(false)
    private var forwardedAnswer = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val restoredAnswerId = savedInstanceState?.getString(STATE_UNLOCK_ANSWER_ID)
        val invitation = ringingInvitation(intent, restoredAnswerId) ?: run {
            finish()
            return
        }
        displayedInvitation = invitation
        VoiceCallNotifications.markHeartbeatLockScreenPresented(invitation.id)
        // The call service restores pending invitations when the process enters the foreground.
        val callService = chatService
        showOverKeyguard()
        enableEdgeToEdge()
        setContent {
            RikkahubTheme {
                val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
                CompositionLocalProvider(LocalSettings provides settings) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(contentAlignment = Alignment.Center) {
                            displayedInvitation?.let { invitation ->
                                val decline = {
                                    if (VoiceCallInviteDeadlines.ownsHeartbeatUnlockAnswer(invitation.id)) {
                                        callService.abandonHeartbeatVoiceCallAnswer(invitation.id)
                                    } else {
                                        callService.declineHeartbeatVoiceCall(invitation.id)
                                    }
                                    finish()
                                }
                                BackHandler(onBack = decline)
                                HeartbeatIncomingCallBanner(
                                    invitation = invitation,
                                    onAnswer = { answer(invitation) },
                                    onDecline = decline,
                                    showReason = false,
                                    answerEnabled = !requestingUnlock,
                                )
                            }
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                VoiceCallInviteDeadlines.heartbeatInvitation.collect { active ->
                    val id = displayedInvitation?.id
                    if (active?.id != id && ringingInvitation(intent, id) == null) finish()
                }
            }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        val invitation = displayedInvitation ?: return
        if (!requestingUnlock && VoiceCallInviteDeadlines.ownsHeartbeatUnlockAnswer(invitation.id)) {
            requestUnlock(invitation)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        displayedInvitation?.id?.takeIf(VoiceCallInviteDeadlines::ownsHeartbeatUnlockAnswer)?.let {
            outState.putString(STATE_UNLOCK_ANSWER_ID, it)
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations && !forwardedAnswer) {
            displayedInvitation?.id?.takeIf(VoiceCallInviteDeadlines::ownsHeartbeatUnlockAnswer)
                ?.let(chatService::abandonHeartbeatVoiceCallAnswer)
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val invitation = ringingInvitation(intent) ?: return
        setIntent(intent)
        if (displayedInvitation?.id != invitation.id) requestingUnlock = false
        displayedInvitation = invitation
        VoiceCallNotifications.markHeartbeatLockScreenPresented(invitation.id)
    }

    private fun ringingInvitation(intent: Intent?, restoredAnswerId: String? = null): VoiceCallInviteDeadline? {
        intent ?: return null
        val id = intent.getStringExtra(EXTRA_ANSWER_HEARTBEAT_CALL) ?: return null
        val token = intent.getStringExtra(EXTRA_ANSWER_HEARTBEAT_TOKEN) ?: return null
        return VoiceCallInviteDeadlines.forTool(this, id)?.takeIf {
            it.heartbeatCaller != null &&
                it.notificationAnswerToken == token &&
                it.status == "pending" &&
                (it.effectiveStatus(System.currentTimeMillis()) == "pending" ||
                    (restoredAnswerId == id && VoiceCallInviteDeadlines.ownsHeartbeatUnlockAnswer(id)))
        }
    }

    @Suppress("DEPRECATION")
    private fun showOverKeyguard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
    }

    private fun answer(invitation: VoiceCallInviteDeadline) {
        if (requestingUnlock || forwardedAnswer) return
        val token = invitation.notificationAnswerToken ?: return
        if (VoiceCallInviteDeadlines.claimHeartbeatNotificationAnswer(this, invitation.id, token, awaitingUnlock = true)) {
            requestUnlock(invitation)
        }
    }

    private fun requestUnlock(invitation: VoiceCallInviteDeadline) {
        val keyguard = getSystemService(KeyguardManager::class.java) ?: run {
            abandonAnswer(invitation.id)
            return
        }
        requestingUnlock = true
        if (!keyguard.isKeyguardLocked) {
            openCall(invitation)
            return
        }
        keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = openCall(invitation)
            override fun onDismissCancelled() = abandonAnswer(invitation.id)
            override fun onDismissError() = abandonAnswer(invitation.id)
        })
    }

    private fun abandonAnswer(id: String) {
        if (isDestroyed || isFinishing || isChangingConfigurations || displayedInvitation?.id != id) return
        if (VoiceCallInviteDeadlines.ownsHeartbeatUnlockAnswer(id)) chatService.abandonHeartbeatVoiceCallAnswer(id)
        finish()
    }

    private fun openCall(invitation: VoiceCallInviteDeadline) {
        if (isFinishing || isDestroyed || isChangingConfigurations || displayedInvitation?.id != invitation.id) return
        if (VoiceCallInviteDeadlines.ownsHeartbeatUnlockAnswer(invitation.id)) {
            // Keep the conversation behind keyguard until the answer action completes system unlock.
            startActivity(Intent(this, RouteActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_ANSWER_HEARTBEAT_CALL, invitation.id)
                putExtra(EXTRA_ANSWER_HEARTBEAT_TOKEN, invitation.notificationAnswerToken)
            })
            forwardedAnswer = true
        }
        finish()
    }

    private companion object {
        const val STATE_UNLOCK_ANSWER_ID = "unlockAnswerId"
    }
}
