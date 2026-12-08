package me.rerere.rikkahub.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.REQUEST_VOICE_CALL_TOOL_NAME
import me.rerere.rikkahub.data.voice.VOICE_CALL_UNAVAILABLE_MESSAGE
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

internal const val VOICE_CALL_INVITE_TIMEOUT_MILLIS = 60_000L
internal const val HEARTBEAT_VOICE_CALL_INVITE_TIMEOUT_MILLIS = 60_000L
internal const val VOICE_CALL_TIMEOUT_REASON = "The voice call was not answered within 60 seconds."
internal const val HEARTBEAT_VOICE_CALL_METADATA = "heartbeat_voice_invitation"

internal fun UIMessagePart.Tool.isHeartbeatVoiceCall() =
    toolName == REQUEST_VOICE_CALL_TOOL_NAME &&
        (metadata?.get(HEARTBEAT_VOICE_CALL_METADATA) as? JsonPrimitive)?.booleanOrNull == true

@Serializable
data class VoiceCallInviteDeadline(
    val id: String,
    val conversationId: String,
    val toolCallId: String? = null,
    val initiatedAtMillis: Long,
    val status: String = "pending",
    val heartbeatCaller: HeartbeatVoiceCallCaller? = null,
    val notificationAnswerToken: String? = null,
    val chatCaller: HeartbeatVoiceCallCaller? = null,
) {
    val caller get() = heartbeatCaller ?: chatCaller
    private val timeoutMillis get() = if (heartbeatCaller == null) VOICE_CALL_INVITE_TIMEOUT_MILLIS else HEARTBEAT_VOICE_CALL_INVITE_TIMEOUT_MILLIS
    val expiresAtMillis get() = initiatedAtMillis + timeoutMillis
    fun remainingMillis(now: Long) = (expiresAtMillis - now).coerceIn(0, timeoutMillis)
    fun effectiveStatus(now: Long) = if (status == "pending" && now >= expiresAtMillis) "missed" else status

    internal fun canPresentHeartbeatInBackground(
        activeId: String?,
        answerClaim: String?,
        foreground: Boolean,
        now: Long,
    ): Boolean = !foreground && id == activeId && id != answerClaim &&
        caller != null && !notificationAnswerToken.isNullOrBlank() && effectiveStatus(now) == "pending"
}

@Serializable
data class HeartbeatVoiceCallCaller(val assistantId: String, val name: String, val reason: String)

/** Invitation lifetime belongs to the call, never to the activity that displays it. */
object VoiceCallInviteDeadlines {
    private const val QUEUED_CHAT_INVITES_KEY = "queued_chat_invitations"
    private const val HEARTBEAT_INVITE_KEY = "heartbeat_active_invitation"
    private const val HEARTBEAT_RECEIPTS_KEY = "heartbeat_pending_receipts"
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val heartbeatTimeoutHandler = Handler(Looper.getMainLooper())
    private var heartbeatTimeout: Runnable? = null
    private var heartbeatForeground = false
    private var heartbeatAnswerClaim: String? = null
    private val mutableHeartbeatInvitation = MutableStateFlow<VoiceCallInviteDeadline?>(null)
    val heartbeatInvitation = mutableHeartbeatInvitation.asStateFlow()
    private fun preferences(context: Context) = context.getSharedPreferences("voice_call_invitations", Context.MODE_PRIVATE)
    private fun read(context: Context, id: String): VoiceCallInviteDeadline? = runCatching {
        preferences(context).getString("invite:$id", null)?.let { json.decodeFromString<VoiceCallInviteDeadline>(it) }
    }.getOrNull()

    fun beginChat(
        context: Context,
        conversationId: String,
        toolCallId: String,
        caller: HeartbeatVoiceCallCaller,
    ): VoiceCallInviteDeadline? = beginIncoming(context, conversationId, toolCallId, caller, heartbeat = false)

    fun beginHeartbeat(
        context: Context,
        conversationId: String,
        toolCallId: String,
        caller: HeartbeatVoiceCallCaller,
    ): VoiceCallInviteDeadline? = beginIncoming(context, conversationId, toolCallId, caller, heartbeat = true)

    private fun beginIncoming(
        context: Context,
        conversationId: String,
        toolCallId: String,
        caller: HeartbeatVoiceCallCaller,
        heartbeat: Boolean,
    ): VoiceCallInviteDeadline? = synchronized(lock) {
        restoreHeartbeat(context)
        if (read(context, toolCallId) != null) return null
        val active = mutableHeartbeatInvitation.value
        if (active != null && heartbeat) return null
        val invite = VoiceCallInviteDeadline(
            toolCallId, conversationId, toolCallId, System.currentTimeMillis(),
            heartbeatCaller = caller.takeIf { heartbeat },
            chatCaller = caller.takeUnless { heartbeat },
            notificationAnswerToken = Uuid.random().toString(),
        )
        val editor = preferences(context).edit()
            .putString("invite:$toolCallId", json.encodeToString(VoiceCallInviteDeadline.serializer(), invite))
            .putString("latest:$conversationId", toolCallId)
        // Concurrent conversations keep their own deadlines. The newest chat can take the
        // global background surface once an earlier chat invitation is resolved.
        if (active == null) editor.putString(HEARTBEAT_INVITE_KEY, toolCallId)
        else editor.putStringSet(
            QUEUED_CHAT_INVITES_KEY,
            preferences(context).getStringSet(QUEUED_CHAT_INVITES_KEY, emptySet()).orEmpty() + toolCallId,
        )
        if (!editor.commit()) return null
        scheduleTimeout(context, invite)
        if (active == null) {
            mutableHeartbeatInvitation.value = invite
            scheduleHeartbeatTimeout(context, invite)
            showCurrentInvitation(context, invite)
        }
        invite
    }

    private fun showCurrentInvitation(context: Context, invite: VoiceCallInviteDeadline) {
        if (heartbeatForeground) {
            if (invite.heartbeatCaller != null) {
                HeartbeatIncomingCallVibration.update(context, invite, foreground = true)
            }
        } else {
            VoiceCallNotifications.showHeartbeat(context, invite)
        }
    }

    fun setHeartbeatForeground(context: Context, foreground: Boolean): VoiceCallInviteDeadline? = synchronized(lock) {
        heartbeatForeground = foreground
        val abandoned = if (foreground) null else heartbeatAnswerClaim?.let {
            finishHeartbeatAnswer(context, it, accepted = false)
        }
        restoreHeartbeat(context)
        mutableHeartbeatInvitation.value?.let { invite ->
            if (heartbeatAnswerClaim == invite.id) {
                HeartbeatIncomingCallVibration.stop(invite.id)
                VoiceCallNotifications.cancelHeartbeat(context, invite.id)
            } else if (foreground) {
                HeartbeatIncomingCallVibration.stop(invite.id)
                VoiceCallNotifications.cancelHeartbeat(context, invite.id)
                showCurrentInvitation(context, invite)
            } else {
                VoiceCallNotifications.showHeartbeat(context, invite)
            }
        }
        abandoned
    }

    private fun restoreHeartbeat(context: Context) {
        val id = preferences(context).getString(HEARTBEAT_INVITE_KEY, null)
        val invite = id?.let { read(context, it) }
        when {
            invite == null || invite.status != "pending" -> {
                mutableHeartbeatInvitation.value = null
                HeartbeatIncomingCallVibration.stop()
                id?.let { VoiceCallNotifications.cancelHeartbeat(context, it) }
                promoteQueuedChat(context)
            }
            invite.id == heartbeatAnswerClaim -> mutableHeartbeatInvitation.value = invite
            invite.effectiveStatus(System.currentTimeMillis()) == "missed" -> expire(context, invite.id)
            else -> {
                mutableHeartbeatInvitation.value = invite
                scheduleHeartbeatTimeout(context, invite)
            }
        }
    }

    private fun promoteQueuedChat(context: Context) {
        val prefs = preferences(context)
        val queued = prefs.getStringSet(QUEUED_CHAT_INVITES_KEY, emptySet()).orEmpty()
        val next = queued.mapNotNull { read(context, it) }
            .filter { it.effectiveStatus(System.currentTimeMillis()) == "pending" }
            .maxByOrNull { it.initiatedAtMillis } ?: return
        if (!prefs.edit().putString(HEARTBEAT_INVITE_KEY, next.id)
                .putStringSet(QUEUED_CHAT_INVITES_KEY, queued - next.id).commit()
        ) return
        mutableHeartbeatInvitation.value = next
        scheduleHeartbeatTimeout(context, next)
        showCurrentInvitation(context, next)
    }

    internal fun <T> withBackgroundHeartbeatInvitation(
        context: Context,
        id: String,
        action: (VoiceCallInviteDeadline) -> T,
    ): T? = synchronized(lock) {
        val invite = read(context, id) ?: return null
        val activeId = preferences(context).getString(HEARTBEAT_INVITE_KEY, null)
        if (!invite.canPresentHeartbeatInBackground(activeId, heartbeatAnswerClaim, heartbeatForeground, System.currentTimeMillis())) {
            return null
        }
        action(invite)
    }

    // Persist the claim before posting so process recovery cannot launch the same lock-screen UI again.
    internal fun claimHeartbeatFullScreen(context: Context, id: String): Boolean = synchronized(lock) {
        val prefs = preferences(context)
        val key = "lastHeartbeatFullScreenInvite"
        prefs.getString(key, null) != id && prefs.edit().putString(key, id).commit()
    }

    // The platform alarm can be deferred. While this process is alive, hide the banner on time too.
    private fun scheduleHeartbeatTimeout(context: Context, invite: VoiceCallInviteDeadline) {
        heartbeatTimeout?.let(heartbeatTimeoutHandler::removeCallbacks)
        val appContext = context.applicationContext
        val timeout = Runnable { expire(appContext, invite.id) }
        heartbeatTimeout = timeout
        heartbeatTimeoutHandler.postDelayed(timeout, invite.remainingMillis(System.currentTimeMillis()))
    }

    private fun scheduleTimeout(context: Context, invite: VoiceCallInviteDeadline) {
        val alarm = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, VoiceCallInviteTimeoutReceiver::class.java)
            .setData(Uri.parse("rikkahub://voice-call-timeout/${Uri.encode(invite.id)}"))
            .putExtra("invitationId", invite.id)
        val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        if (Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms()) alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, invite.expiresAtMillis, pending)
        else alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, invite.expiresAtMillis, pending)
        Log.i("VoiceCallFlow", "invitation started id=${invite.id} timeoutMs=${invite.expiresAtMillis - invite.initiatedAtMillis}")
    }

    fun forTool(context: Context, toolCallId: String): VoiceCallInviteDeadline? = synchronized(lock) { read(context, toolCallId) }
    fun latest(context: Context, conversationId: String): VoiceCallInviteDeadline? = synchronized(lock) {
        preferences(context).getString("latest:$conversationId", null)?.let { read(context, it) }
    }
    fun complete(context: Context, toolCallId: String, answered: Boolean, reason: String) = synchronized(lock) {
        val invite = read(context, toolCallId) ?: return@synchronized
        if (invite.heartbeatCaller != null) return@synchronized
        if (invite.status != "pending" && invite.status != "missed") return@synchronized
        val status = when {
            invite.effectiveStatus(System.currentTimeMillis()) == "missed" -> "missed"
            answered -> "answered"
            reason.contains("not answered", ignoreCase = true) -> "missed"
            reason == VOICE_CALL_UNAVAILABLE_MESSAGE -> "failed"
            else -> "declined"
        }
        finishChat(context, invite, status)
        Log.i("VoiceCallFlow", "invitation resolved id=${invite.id} status=$status")
    }

    internal fun recordForegroundChatAnswer(context: Context, id: String): Boolean = synchronized(lock) {
        val invite = read(context, id) ?: return true
        if (invite.heartbeatCaller != null || invite.status != "pending" || heartbeatAnswerClaim == id) return false
        if (invite.effectiveStatus(System.currentTimeMillis()) == "missed") {
            expire(context, id)
            return false
        }
        finishChat(context, invite, "answered")
    }

    private fun finishChat(
        context: Context,
        invite: VoiceCallInviteDeadline,
        status: String,
        queueReceipt: Boolean = false,
    ): Boolean {
        val prefs = preferences(context)
        val active = prefs.getString(HEARTBEAT_INVITE_KEY, null) == invite.id
        val editor = prefs.edit()
            .putString("invite:${invite.id}", json.encodeToString(VoiceCallInviteDeadline.serializer(), invite.copy(status = status)))
            .putStringSet(
                QUEUED_CHAT_INVITES_KEY,
                prefs.getStringSet(QUEUED_CHAT_INVITES_KEY, emptySet()).orEmpty() - invite.id,
            )
        if (active) editor.remove(HEARTBEAT_INVITE_KEY)
        if (queueReceipt) {
            editor.putStringSet(HEARTBEAT_RECEIPTS_KEY, prefs.getStringSet(HEARTBEAT_RECEIPTS_KEY, emptySet()).orEmpty() + invite.id)
        }
        if (!editor.commit()) return false
        if (heartbeatAnswerClaim == invite.id) heartbeatAnswerClaim = null
        HeartbeatIncomingCallVibration.stop(invite.id)
        VoiceCallNotifications.cancelHeartbeat(context, invite.id)
        if (active) {
            mutableHeartbeatInvitation.value = null
            heartbeatTimeout?.let(heartbeatTimeoutHandler::removeCallbacks)
            heartbeatTimeout = null
            promoteQueuedChat(context)
        }
        return true
    }

    internal fun dismissChat(context: Context, id: String): VoiceCallInviteDeadline? = synchronized(lock) {
        val invite = read(context, id) ?: return null
        if (invite.chatCaller == null || invite.status != "pending" || heartbeatAnswerClaim == id) return null
        if (invite.effectiveStatus(System.currentTimeMillis()) == "missed") {
            expire(context, id)
            return null
        }
        invite.takeIf { finishChat(context, it, "declined", queueReceipt = true) }
    }

    fun resolveHeartbeat(context: Context, id: String, status: String): VoiceCallInviteDeadline? = synchronized(lock) {
        val invite = read(context, id) ?: return null
        if (invite.heartbeatCaller == null || invite.status != "pending" || heartbeatAnswerClaim == id) return null
        if (invite.effectiveStatus(System.currentTimeMillis()) == "missed") {
            expire(context, id)
            return null
        }
        finishHeartbeat(context, invite, status)
    }

    fun claimHeartbeatAnswer(context: Context, id: String): Boolean = synchronized(lock) {
        val invite = read(context, id) ?: return false
        if (heartbeatAnswerClaim != null || invite.caller == null || invite.status != "pending" ||
            preferences(context).getString(HEARTBEAT_INVITE_KEY, null) != id) return false
        if (invite.effectiveStatus(System.currentTimeMillis()) == "missed") {
            expire(context, id)
            return false
        }
        // Count a timely tap before navigation or TTS initialization. Process death restores the original deadline.
        heartbeatAnswerClaim = id
        mutableHeartbeatInvitation.value = invite
        HeartbeatIncomingCallVibration.stop(id)
        VoiceCallNotifications.cancelHeartbeat(context, id)
        true
    }

    fun claimHeartbeatNotificationAnswer(
        context: Context,
        id: String,
        token: String,
    ): Boolean = synchronized(lock) {
        val invitation = read(context, id) ?: return false
        // The launcher Activity is exported. Only the notification's immutable PendingIntent has this token.
        if (invitation.notificationAnswerToken != token) return false
        claimHeartbeatAnswer(context, id)
    }

    fun ownsHeartbeatAnswer(id: String): Boolean = synchronized(lock) { heartbeatAnswerClaim == id }

    fun finishHeartbeatAnswer(context: Context, id: String, accepted: Boolean): VoiceCallInviteDeadline? = synchronized(lock) {
        if (heartbeatAnswerClaim != id) return null
        val invite = read(context, id) ?: return null
        val status = if (accepted) "answered" else "unavailable"
        if (invite.heartbeatCaller != null) finishHeartbeat(context, invite, status)
        else if (finishChat(context, invite, status, queueReceipt = !accepted)) invite.copy(status = status) else null
    }

    private fun finishHeartbeat(context: Context, invite: VoiceCallInviteDeadline, status: String): VoiceCallInviteDeadline? {
        val resolved = invite.copy(status = status)
        val prefs = preferences(context)
        val editor = prefs.edit().putString("invite:${invite.id}", json.encodeToString(VoiceCallInviteDeadline.serializer(), resolved))
        if (prefs.getString(HEARTBEAT_INVITE_KEY, null) == invite.id) editor.remove(HEARTBEAT_INVITE_KEY)
        if (status != "answered") {
            editor.putStringSet(HEARTBEAT_RECEIPTS_KEY, prefs.getStringSet(HEARTBEAT_RECEIPTS_KEY, emptySet()).orEmpty() + invite.id)
        }
        if (!editor.commit()) return null
        HeartbeatIncomingCallVibration.stop(invite.id)
        if (heartbeatAnswerClaim == invite.id) {
            heartbeatAnswerClaim = null
        }
        if (mutableHeartbeatInvitation.value?.id == invite.id) {
            mutableHeartbeatInvitation.value = null
            heartbeatTimeout?.let(heartbeatTimeoutHandler::removeCallbacks)
            heartbeatTimeout = null
        }
        VoiceCallNotifications.cancelHeartbeat(context, invite.id)
        promoteQueuedChat(context)
        Log.i("VoiceCallFlow", "invitation resolved id=${invite.id} status=$status")
        return resolved
    }

    fun pendingReceipts(context: Context): List<VoiceCallInviteDeadline> = synchronized(lock) {
        preferences(context).getStringSet(HEARTBEAT_RECEIPTS_KEY, emptySet()).orEmpty()
            .mapNotNull { read(context, it) }
    }

    fun acknowledgeReceipt(context: Context, id: String) = synchronized(lock) {
        val prefs = preferences(context)
        val pending = prefs.getStringSet(HEARTBEAT_RECEIPTS_KEY, emptySet()).orEmpty()
        prefs.edit().putStringSet(HEARTBEAT_RECEIPTS_KEY, pending - id).apply()
    }

    fun expire(context: Context, id: String): Job? = synchronized(lock) {
        val invite = read(context, id) ?: return@synchronized null
        if (invite.status != "pending" || heartbeatAnswerClaim == id || System.currentTimeMillis() < invite.expiresAtMillis) return@synchronized null
        if (invite.heartbeatCaller != null) {
            val resolved = finishHeartbeat(context, invite, "missed") ?: return@synchronized null
            return@synchronized GlobalContext.getOrNull()?.get<ChatService>()?.recordHeartbeatVoiceCallOutcome(resolved)
        }
        if (!finishChat(context, invite, "missed", queueReceipt = true)) return@synchronized null
        GlobalContext.getOrNull()?.get<ChatService>()?.recordIncomingVoiceCallOutcome(invite.copy(status = "missed"))
    }

}

class VoiceCallInviteTimeoutReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val id = intent?.getStringExtra("invitationId") ?: return
        val pending = goAsync()
        try {
            val delivery = VoiceCallInviteDeadlines.expire(context, id)
            if (delivery == null) pending.finish() else delivery.invokeOnCompletion { pending.finish() }
        } catch (error: Exception) {
            pending.finish()
            Log.w("VoiceCallFlow", "expiry receipt deferred id=$id error=${error::class.simpleName}")
        }
    }
}
