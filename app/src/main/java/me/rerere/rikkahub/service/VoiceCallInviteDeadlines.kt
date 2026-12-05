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

internal const val VOICE_CALL_INVITE_TIMEOUT_MILLIS = 30_000L
internal const val HEARTBEAT_VOICE_CALL_INVITE_TIMEOUT_MILLIS = 60_000L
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
) {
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
        heartbeatCaller != null && !notificationAnswerToken.isNullOrBlank() && effectiveStatus(now) == "pending"
}

@Serializable
data class HeartbeatVoiceCallCaller(val assistantId: String, val name: String, val reason: String)

/** Invitation lifetime belongs to the call, never to the activity that displays it. */
object VoiceCallInviteDeadlines {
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

    fun begin(context: Context, conversationId: String, toolCallId: String?): VoiceCallInviteDeadline = synchronized(lock) {
        val id = toolCallId ?: Uuid.random().toString()
        val invite = read(context, id) ?: VoiceCallInviteDeadline(id, conversationId, toolCallId, System.currentTimeMillis())
        val prefs = preferences(context)
        prefs.getString("latest:$conversationId", null)?.takeIf { it != id }?.let { oldId ->
            read(context, oldId)?.takeIf { it.heartbeatCaller == null }?.let { old ->
                save(context, old.copy(status = "superseded"))
                if (old.toolCallId == null) prefs.edit().remove("invite:$oldId").apply()
            }
        }
        save(context, invite)
        prefs.edit().putString("latest:$conversationId", id).apply()
        scheduleTimeout(context, invite)
        invite
    }

    fun beginHeartbeat(
        context: Context,
        conversationId: String,
        toolCallId: String,
        caller: HeartbeatVoiceCallCaller,
    ): VoiceCallInviteDeadline? = synchronized(lock) {
        restoreHeartbeat(context)
        if (mutableHeartbeatInvitation.value != null || read(context, toolCallId) != null) return null
        val invite = VoiceCallInviteDeadline(
            toolCallId, conversationId, toolCallId, System.currentTimeMillis(),
            heartbeatCaller = caller, notificationAnswerToken = Uuid.random().toString(),
        )
        val saved = preferences(context).edit()
            .putString("invite:$toolCallId", json.encodeToString(VoiceCallInviteDeadline.serializer(), invite))
            .putString("latest:$conversationId", toolCallId)
            .putString(HEARTBEAT_INVITE_KEY, toolCallId)
            .commit()
        if (!saved) return null
        mutableHeartbeatInvitation.value = invite
        scheduleTimeout(context, invite)
        scheduleHeartbeatTimeout(context, invite)
        if (heartbeatForeground) {
            HeartbeatIncomingCallVibration.update(context, invite, foreground = true)
        } else {
            VoiceCallNotifications.showHeartbeat(context, invite)
        }
        invite
    }

    fun setHeartbeatForeground(context: Context, foreground: Boolean): VoiceCallInviteDeadline? = synchronized(lock) {
        heartbeatForeground = foreground
        val abandoned = if (foreground) null else heartbeatAnswerClaim?.let {
            finishHeartbeatAnswer(context, it, accepted = false)
        }
        restoreHeartbeat(context)
        mutableHeartbeatInvitation.value?.let { invite ->
            if (heartbeatAnswerClaim == invite.id) {
                VoiceCallNotifications.cancelHeartbeat(context, invite.id)
            } else if (foreground) {
                VoiceCallNotifications.cancelHeartbeat(context, invite.id)
                HeartbeatIncomingCallVibration.update(context, invite, foreground = true)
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
            }
            invite.id == heartbeatAnswerClaim -> mutableHeartbeatInvitation.value = invite
            invite.effectiveStatus(System.currentTimeMillis()) == "missed" -> expire(context, invite.id)
            else -> {
                mutableHeartbeatInvitation.value = invite
                scheduleHeartbeatTimeout(context, invite)
            }
        }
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
        save(context, invite.copy(status = status))
        Log.i("VoiceCallFlow", "invitation resolved id=${invite.id} status=$status")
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
        if (heartbeatAnswerClaim != null || invite.heartbeatCaller == null || invite.status != "pending") return false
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
        finishHeartbeat(context, invite, if (accepted) "answered" else "unavailable")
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
        save(context, invite.copy(status = "missed"))
        VoiceCallNotifications.cancel(context, invite.conversationId)
        runCatching { invite.toolCallId?.let { toolId ->
            val service = GlobalContext.get().get<ChatService>()
            val conversationId = Uuid.parse(invite.conversationId)
            val pending = service.getConversationFlow(conversationId).value.currentMessages.any { message ->
                message.parts.any { it is UIMessagePart.Tool && it.toolName == "request_voice_call" && it.toolCallId == toolId && it.isPending }
            }
            if (pending) service.handleToolApproval(conversationId, toolId, false, "The voice call was not answered within 30 seconds.")
        } }.onFailure { Log.w("VoiceCallFlow", "expiry receipt deferred id=$id error=${it::class.simpleName}") }
        Log.i("VoiceCallFlow", "invitation expired id=$id")
        null
    }
    private fun save(context: Context, invite: VoiceCallInviteDeadline): Boolean =
        preferences(context).edit().putString("invite:${invite.id}", json.encodeToString(VoiceCallInviteDeadline.serializer(), invite)).commit()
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
