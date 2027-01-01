package me.rerere.rikkahub.personal.heartbeat

import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.ai.mcp.McpPollingMeta
import me.rerere.ai.ui.UIMessagePart
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

internal object BackgroundGenerationGate {
    private val active = ConcurrentHashMap.newKeySet<Uuid>()
    fun tryEnter(conversationId: Uuid) = active.add(conversationId)
    fun leave(conversationId: Uuid) { active.remove(conversationId) }
}

internal const val MAX_POLLING_DURATION_MS = 3 * 60 * 60 * 1000L
internal const val WATCH_IDLE_MS = 15 * 60 * 1000L
internal const val URGENT_TTL_MS = 10 * 60 * 1000L
internal const val URGENT_DEBOUNCE_SEC = 3L
private const val BUSY_BACKOFF_MS = 5_000L
private const val MAX_BUSY_RETRIES = 3
private const val MAX_QUEUED_USER_MESSAGES = 256

internal data class PollBatch(
    val urgentParts: List<UIMessagePart>,
    val normalParts: List<UIMessagePart>,
    val queuedElapsedMs: Long = 0L,
) {
    val parts: List<UIMessagePart> get() = urgentParts + normalParts
    val hasUrgent: Boolean get() = urgentParts.isNotEmpty()
}

// The scheduler and the transport race at the last possible point before an external effect.
internal class PollAttempt(val batch: PollBatch) {
    private var preempted = false
    private var committing = false
    @Volatile var sent = false
        private set

    @Synchronized fun preempt(): Boolean {
        if (batch.hasUrgent || sent || committing || preempted) return false
        preempted = true
        return true
    }

    @Synchronized fun beforeSend() {
        if (preempted) throw CancellationException("Polling batch superseded")
        sent = true
    }

    @Synchronized fun beginCommit(): Boolean {
        if (preempted) return false
        committing = true
        return true
    }
}

private val urgentUserTextPattern = Regex(
    """(?i)(?:用户弹幕|观众弹幕|房主弹幕|用户发言|用户消息|弹幕消息|user[_\s-]?(?:danmaku|message|chat|comment)|viewer[_\s-]?danmaku)"""
)

private fun isUrgentUserText(text: String): Boolean = urgentUserTextPattern.containsMatchIn(text)

internal class PollingSession(val startedAtMs: Long) {
    val taskId = Uuid.random().toString()
    @Volatile var manuallyEnded = false
    @Volatile var title: String? = null
    @Volatile var boundConversationId: Uuid? = null
        private set
    @Volatile var cardSaved = false

    // Only the loop binds a session. Workers may observe the binding but cannot move it.
    fun bind(id: Uuid) {
        check(boundConversationId == null || boundConversationId == id)
        boundConversationId = id
    }
}

// Owned by a single polling loop. An in-flight batch stays separate from new ticks.
internal class McpPollingCoordinator(val startedAt: Long) {
    @Volatile var session: PollingSession? = null
        private set
    private var remoteId: String? = null
    private var stoppedUntilNextSession = false

    fun stopUntilNextSession() {
        val stoppedId = remoteId
        reset()
        stoppedUntilNextSession = true
        remoteId = stoppedId
    }
    val taskId get() = session?.taskId
    @Volatile var protocolFormat = "generic"
        private set
    @Volatile var activeWatchStartedAt: Long? = null
        private set
    @Volatile private var idleSince: Long? = null
    @Volatile private var pausedMs = 0L
    val expiresAt get() = activeWatchStartedAt?.let { it + MAX_POLLING_DURATION_MS + pausedMs }
    var hasMaterial = false
        private set

    fun expired(now: Long) = expiresAt?.let { (idleSince ?: now) >= it } == true

    // Readers in model and tool callbacks need a single snapshot across idle/active transitions.
    @Volatile var deadline = startedAt + WATCH_IDLE_MS
        private set

    fun resetIfIdle(now: Long): Boolean {
        val since = idleSince ?: return false
        if (activeWatchStartedAt == null || now - since < WATCH_IDLE_MS) return false
        reset()
        return true
    }

    private fun reset() {
        activeWatchStartedAt = null
        idleSince = null
        session = null
        remoteId = null
        stoppedUntilNextSession = false
        pausedMs = 0
        hasMaterial = false
        lastInference = null
        lastInferenceFinishedAt = null
        retryNeedsTick = false
        busyBackoffUntil = 0L
        staleImagesDropped = 0
        inFlightUrgent = emptyList()
        inFlightNormal = emptyList()
        urgentPending.clear()
        pending.clear()
    }

    // Keep the expired remote id as a tombstone until a new id or a full idle interval.
    fun discardExpiredBatch() {
        inFlightUrgent = emptyList()
        inFlightNormal = emptyList()
        busyBackoffUntil = 0L
        session = null
        hasMaterial = false
        urgentPending.clear()
        pending.clear()
    }

    private fun idle(now: Long) {
        hasMaterial = false
        if (idleSince == null) {
            idleSince = now
            // Waiting for the first material is already timed from activation or a room switch.
            if (activeWatchStartedAt != null) deadline = now + WATCH_IDLE_MS
        }
    }

    var pollSeconds = 10L
        private set
    var inferenceSeconds = 30L
        private set
    var pollConfigured = false
        private set
    var inferenceConfigured = false
        private set
    var successfulTicks = 0
        private set
    private var remoteFailures = 0
    val backoffPollSec: Long
        get() {
            val standby = activeWatchStartedAt == null
            return if (standby || expired(System.currentTimeMillis())) maxOf(pollSeconds, 30L)
            else maxOf(pollSeconds, remoteFailures * 10L)
        }

    var failures = 0
        private set
    var lastInference: Long? = null
        private set
    private var lastInferenceFinishedAt: Long? = null
    private var busyBackoffUntil = 0L
    private var retryNeedsTick = false
    private var ticksAtDispatch = 0
    var staleImagesDropped = 0
        private set
    private data class BufferedPart(
        val receivedAtMs: Long, val part: UIMessagePart, val receivedElapsedMs: Long, val retries: Int = 0,
    )
    private val urgentPending = ArrayDeque<BufferedPart>()
    private val pending = ArrayDeque<BufferedPart>()
    private var inFlightUrgent = emptyList<BufferedPart>()
    private var inFlightNormal = emptyList<BufferedPart>()
    val urgentCount get() = urgentPending.size
    val hasPendingWork get() = urgentPending.isNotEmpty() || pending.isNotEmpty()
    val images get() = pending.count { it.part is UIMessagePart.Image }
    val texts get() = pending.size - images

    fun accept(
        meta: JsonObject?, parts: List<UIMessagePart>, now: Long = System.currentTimeMillis(),
        elapsedMs: Long = now,
    ): Boolean {
        failures = 0
        val fields = McpPollingMeta(meta)
        fields.format?.let { protocolFormat = it }
        fields.pollIntervalSec?.let {
            pollSeconds = it.coerceIn(2L, 10800L)
            pollConfigured = true
        }
        fields.minInferenceIntervalSec?.let {
            inferenceSeconds = it.coerceIn(1L, 10800L)
            inferenceConfigured = true
        }
        if (fields.sessionEnded) {
            reset()
            return false
        }
        discardStale(now)
        val nextId = fields.sessionId
        // A manual stop or lost binding must outlive repeated ticks from the same room, including ticks without an ID.
        if (stoppedUntilNextSession) {
            if (fields.hasMaterial != false && (nextId == null || nextId == remoteId)) return false
            reset()
        }
        if (activeWatchStartedAt != null && nextId != null && nextId != remoteId) {
            reset()
            deadline = now + WATCH_IDLE_MS
        }
        val material = fields.hasMaterial
        val hasUrgentMeta = fields.hasUrgentMessage || fields.urgentTexts.isNotEmpty()
        val effectiveMaterial = material == true || hasUrgentMeta
        if (activeWatchStartedAt == null && effectiveMaterial) {
            remoteId = nextId
            session = PollingSession(now)
        }
        fields.sessionTitle?.let { session?.title = it.take(256) }
        if (!effectiveMaterial) {
            if (material == false) {
                idle(now)
                // Healthy empty ticks unblock a failed urgent retry so user input is not stranded waiting for frames.
                if (urgentPending.isNotEmpty()) retryNeedsTick = false
            }
            return false
        }
        if (activeWatchStartedAt == null) activeWatchStartedAt = now
        else idleSince?.let { pausedMs += (now - it).coerceAtLeast(0) }
        idleSince = null
        deadline = requireNotNull(expiresAt)
        remoteFailures = 0
        hasMaterial = !expired(now)
        if (!hasMaterial) return false
        retryNeedsTick = false
        val previousSize = pending.size
        val previousUrgent = urgentPending.lastOrNull()
        for (urgentText in fields.urgentTexts) {
            addUrgent(BufferedPart(now, UIMessagePart.Text(urgentText.takeLast(8000)), elapsedMs))
        }
        for (part in parts) when (part) {
            is UIMessagePart.Image -> if (part.url.length <= 8_000_000) pending.add(BufferedPart(now, part, elapsedMs))
            is UIMessagePart.Text -> if (part.text.isNotBlank()) {
                val clipped = part.copy(text = part.text.takeLast(8000))
                if ((fields.hasUrgentMessage && fields.urgentTexts.isEmpty()) || isUrgentUserText(clipped.text)) {
                    addUrgent(BufferedPart(now, clipped, elapsedMs))
                } else if (pending.none { it.retries > 0 && it.part == clipped }) {
                    pending.add(BufferedPart(now, clipped, elapsedMs))
                }
            }
            else -> Unit
        }
        if (pending.size == previousSize && urgentPending.lastOrNull() === previousUrgent) return false
        successfulTicks++
        trim()
        return true
    }

    private fun trim() {
        while (images > 2) pending.removeAt(pending.indexOfFirst { it.part is UIMessagePart.Image })
        var chars = 0
        var count = 0
        // A one-shot notification already consumed by the bridge takes priority over fresh frames.
        val indices = pending.indices.reversed().sortedByDescending { pending[it].retries > 0 }
        val overflow = mutableListOf<Int>()
        for (i in indices) {
            val text = pending[i].part as? UIMessagePart.Text ?: continue
            if (count == 16 || chars + text.text.length > 8000) overflow += i else {
                chars += text.text.length
                count++
            }
        }
        for (i in overflow.sortedDescending()) pending.removeAt(i)
    }

    // Bound untrusted bridge payloads even while foreground activity blocks delivery.
    private fun addUrgent(part: BufferedPart) {
        while (urgentPending.size >= MAX_QUEUED_USER_MESSAGES) urgentPending.removeFirst()
        urgentPending.add(part)
    }

    // Apply the prompt budget per batch, leaving newer user messages queued for the next turn.
    private fun takeUrgent(): List<BufferedPart> {
        var chars = 0
        return buildList {
            while (urgentPending.isNotEmpty() && size < 32) {
                val text = urgentPending.first().part as UIMessagePart.Text
                chars += text.text.length
                if (chars > 8000) break
                add(urgentPending.removeFirst())
            }
        }
    }

    fun failed(category: String? = "connection", now: Long = System.currentTimeMillis()) {
        // Authorization changes and malformed responses break a streak of network failures.
        failures = if (category == "connection" || category == "timeout") failures + 1 else 0
        if (category == "remote_tool") {
            idle(now)
            remoteFailures = (remoteFailures + 1).coerceAtMost(3)
        }
    }

    fun finishInference(
        result: PollResult, batch: List<UIMessagePart>, now: Long = System.currentTimeMillis(),
        sent: Boolean = false,
    ): String {
        // A remote call may have succeeded even if the reply or its local commit failed.
        if (sent && (result == PollResult.BUSY || result == PollResult.FAILED) && ownsBatch(batch)) {
            inFlightUrgent = emptyList()
            inFlightNormal = emptyList()
            busyBackoffUntil = now + BUSY_BACKOFF_MS
            return if (result == PollResult.BUSY) "inference_skipped_busy" else "inference_failed"
        }
        val stage = when (result) {
            PollResult.PASS, PollResult.REPLIED -> {
                lastInferenceFinishedAt = now
                busyBackoffUntil = 0L
                if (result == PollResult.PASS) "inference_pass" else "inference_replied"
            }
            PollResult.BUSY -> {
                if (!ownsBatch(batch)) return "inference_skipped_busy"
                val freshImage = images > 0
                val seen = mutableSetOf<UIMessagePart>()
                fun replay(items: List<BufferedPart>) = items.mapNotNull { item ->
                    if (item.retries >= MAX_BUSY_RETRIES || !seen.add(item.part)) null
                    else item.copy(retries = item.retries + 1)
                }
                urgentPending.addAll(0, inFlightUrgent)
                seen.addAll(urgentPending.map { it.part })
                val normal = replay(inFlightNormal.filterNot { freshImage && it.part is UIMessagePart.Image })
                pending.removeAll { it.part in seen }
                pending.addAll(0, normal)
                trim()
                busyBackoffUntil = now + BUSY_BACKOFF_MS
                "inference_skipped_busy"
            }
            PollResult.FAILED -> {
                // A fast failure must not replay the same inputs on every wake-up between ticks.
                // Overflow already queued at dispatch is not a new tick.
                retryNeedsTick = !hasPendingWork || successfulTicks == ticksAtDispatch
                restore(batch)
                "inference_failed"
            }
        }
        inFlightUrgent = emptyList()
        inFlightNormal = emptyList()
        return stage
    }

    fun clearFailures() { failures = 0 }

    fun silentPause(reason: String?) = reason == "consecutive_failures" && successfulTicks == 0

    fun stopReason(now: Long) = when {
        failures >= 20 -> "consecutive_failures"
        expired(now) -> "expired_3h"
        else -> null
    }

    fun ready(now: Long): Boolean {
        val cooldownSec = if (urgentPending.isNotEmpty()) minOf(inferenceSeconds, URGENT_DEBOUNCE_SEC) else inferenceSeconds
        return activeWatchStartedAt != null && !retryNeedsTick && hasPendingWork && stopReason(now) == null &&
            now >= busyBackoffUntil &&
            lastInferenceFinishedAt?.let { now - it >= cooldownSec * 1000 } != false
    }

    private fun discardStale(now: Long) {
        for (i in pending.indices.reversed()) {
            val item = pending[i]
            val age = now - item.receivedAtMs
            if (item.part is UIMessagePart.Image) {
                if (age > 15_000L) {
                    pending.removeAt(i)
                    staleImagesDropped++
                }
            } else if (age > 30_000L) pending.removeAt(i)
        }
        for (i in urgentPending.indices.reversed()) {
            if (now - urgentPending[i].receivedAtMs > URGENT_TTL_MS) urgentPending.removeAt(i)
        }
    }

    fun takeBatch(now: Long, idle: Boolean): PollBatch? {
        if (!idle || !ready(now)) return null
        staleImagesDropped = 0
        discardStale(now)
        if (!hasPendingWork) return null
        lastInference = now
        ticksAtDispatch = successfulTicks
        busyBackoffUntil = 0L
        inFlightUrgent = takeUrgent()
        inFlightNormal = pending.toList()
        pending.clear()
        return PollBatch(
            inFlightUrgent.map { it.part }, inFlightNormal.map { it.part },
            (inFlightUrgent.firstOrNull() ?: inFlightNormal.first()).receivedElapsedMs,
        )
    }

    fun take(now: Long, idle: Boolean): List<UIMessagePart>? = takeBatch(now, idle)?.parts

    private fun ownsBatch(batch: List<UIMessagePart>): Boolean {
        val all = inFlightUrgent + inFlightNormal
        return batch.isNotEmpty() && batch.size == all.size && batch.indices.all { batch[it] === all[it].part }
    }

    fun restore(batch: List<UIMessagePart>) {
        // Failed attempts must not refresh old frames or reinsert a batch discarded on a session change.
        if (!ownsBatch(batch)) return
        urgentPending.addAll(0, inFlightUrgent)
        pending.addAll(0, inFlightNormal)
        inFlightUrgent = emptyList()
        inFlightNormal = emptyList()
        trim()
    }
}
