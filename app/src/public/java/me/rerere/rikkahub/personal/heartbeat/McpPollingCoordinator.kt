package me.rerere.rikkahub.personal.heartbeat

import kotlinx.serialization.json.JsonObject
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
internal const val BUSY_URGENT_BACKOFF_MS = 5_000L

internal data class PollBatch(
    val urgentParts: List<UIMessagePart>,
    val normalParts: List<UIMessagePart>,
) {
    val parts: List<UIMessagePart> get() = urgentParts + normalParts
    val hasUrgent: Boolean get() = urgentParts.isNotEmpty()
}

private val urgentUserTextPattern = Regex(
    """(?i)(?:用户弹幕|观众弹幕|房主弹幕|用户发言|用户消息|弹幕消息|user[_\s-]?(?:danmaku|message|chat|comment)|viewer[_\s-]?danmaku)"""
)

private fun isUrgentUserText(text: String): Boolean = urgentUserTextPattern.containsMatchIn(text)

internal class PollingSession(val startedAtMs: Long) {
    val taskId = Uuid.random().toString()
    @Volatile var manuallyEnded = false
    @Volatile var title: String? = null
    // Only the inference worker writes this set. The loop joins it before closing all windows.
    val windows = mutableSetOf<Uuid>()
}

// Owned by a single polling loop. An in-flight batch stays separate from new ticks.
internal class McpPollingCoordinator(val startedAt: Long) {
    @Volatile var session: PollingSession? = null
        private set
    private var remoteId: String? = null
    private var manuallyStopped = false

    fun endManually() {
        val stoppedId = remoteId
        reset()
        manuallyStopped = true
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

    // An expired window keeps probing for the end of the film, never for inference.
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
        manuallyStopped = false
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
        if (idleSince == null) idleSince = now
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
    var staleImagesDropped = 0
        private set
    private data class BufferedPart(val receivedAtMs: Long, val part: UIMessagePart)
    private val urgentPending = ArrayDeque<BufferedPart>()
    private val pending = ArrayDeque<BufferedPart>()
    private var inFlightUrgent = emptyList<BufferedPart>()
    private var inFlightNormal = emptyList<BufferedPart>()
    val urgentCount get() = urgentPending.size
    val hasPendingWork get() = urgentPending.isNotEmpty() || pending.isNotEmpty()
    val images get() = pending.count { it.part is UIMessagePart.Image }
    val texts get() = pending.size - images

    fun accept(meta: JsonObject?, parts: List<UIMessagePart>, now: Long = System.currentTimeMillis()): Boolean {
        failures = 0
        val fields = McpPollingMeta(meta)
        fields.format?.let { protocolFormat = it }
        fields.pollIntervalSec?.let {
            pollSeconds = it.coerceIn(2L, 10800L)
            pollConfigured = true
        }
        fields.minInferenceIntervalSec?.let {
            inferenceSeconds = it.coerceIn(10L, 10800L)
            inferenceConfigured = true
        }
        if (fields.sessionEnded) {
            reset()
            return false
        }
        val nextId = fields.sessionId
        // A manual stop must outlive repeated ticks from the same room, including ticks without an ID.
        if (manuallyStopped) {
            if (fields.hasMaterial != false && (nextId == null || nextId == remoteId)) return false
            reset()
        }
        if (activeWatchStartedAt != null && nextId != null && nextId != remoteId) reset()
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
        remoteFailures = 0
        hasMaterial = !expired(now)
        if (!hasMaterial) return false
        retryNeedsTick = false
        val previousSize = pending.size + urgentPending.size
        for (urgentText in fields.urgentTexts) {
            urgentPending.add(BufferedPart(now, UIMessagePart.Text(urgentText.takeLast(8000))))
        }
        for (part in parts) when (part) {
            is UIMessagePart.Image -> if (part.url.length <= 8_000_000) pending.add(BufferedPart(now, part))
            is UIMessagePart.Text -> if (part.text.isNotBlank()) {
                val clipped = part.copy(text = part.text.takeLast(8000))
                if ((fields.hasUrgentMessage && fields.urgentTexts.isEmpty()) || isUrgentUserText(clipped.text)) {
                    urgentPending.add(BufferedPart(now, clipped))
                } else {
                    pending.add(BufferedPart(now, clipped))
                }
            }
            else -> Unit
        }
        if (pending.size + urgentPending.size == previousSize) return false
        successfulTicks++
        trim()
        trimUrgent()
        return true
    }

    private fun trim() {
        while (images > 2) pending.removeAt(pending.indexOfFirst { it.part is UIMessagePart.Image })
        var chars = 0
        var count = 0
        for (i in pending.indices.reversed()) {
            val text = pending[i].part as? UIMessagePart.Text ?: continue
            chars += text.text.length
            if (++count > 16 || chars > 8000) pending.removeAt(i)
        }
    }

    private fun trimUrgent() {
        var chars = 0
        var count = 0
        for (i in urgentPending.indices.reversed()) {
            val text = urgentPending[i].part as? UIMessagePart.Text ?: continue
            chars += text.text.length
            if (++count > 32 || chars > 8000) urgentPending.removeAt(i)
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

    fun finishInference(result: PollResult, batch: List<UIMessagePart>, now: Long = System.currentTimeMillis()): String {
        val stage = when (result) {
            PollResult.PASS, PollResult.REPLIED -> {
                lastInferenceFinishedAt = now
                busyBackoffUntil = 0L
                if (result == PollResult.PASS) "inference_pass" else "inference_replied"
            }
            PollResult.BUSY -> {
                val all = inFlightUrgent + inFlightNormal
                if (inFlightUrgent.isNotEmpty() && batch.size == all.size && batch.indices.all { batch[it] === all[it].part }) {
                    urgentPending.addAll(0, inFlightUrgent)
                    trimUrgent()
                    busyBackoffUntil = now + BUSY_URGENT_BACKOFF_MS
                }
                "inference_skipped_busy"
            }
            PollResult.FAILED -> {
                // A fast failure must not replay the same inputs on every wake-up between ticks.
                retryNeedsTick = !hasPendingWork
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

    fun takeBatch(now: Long, idle: Boolean): PollBatch? {
        if (!idle || !ready(now)) return null
        val newestImage = pending.indexOfLast { it.part is UIMessagePart.Image }
        staleImagesDropped = 0
        for (i in pending.indices.reversed()) {
            val item = pending[i]
            val age = now - item.receivedAtMs
            if (item.part is UIMessagePart.Image) {
                if (i != newestImage && age > 20_000L) {
                    pending.removeAt(i)
                    staleImagesDropped++
                }
            } else if (age > 60_000L) pending.removeAt(i)
        }
        for (i in urgentPending.indices.reversed()) {
            if (now - urgentPending[i].receivedAtMs > URGENT_TTL_MS) urgentPending.removeAt(i)
        }
        if (!hasPendingWork) return null
        lastInference = now
        busyBackoffUntil = 0L
        inFlightUrgent = urgentPending.toList()
        inFlightNormal = pending.toList()
        urgentPending.clear()
        pending.clear()
        return PollBatch(inFlightUrgent.map { it.part }, inFlightNormal.map { it.part })
    }

    fun take(now: Long, idle: Boolean): List<UIMessagePart>? = takeBatch(now, idle)?.parts

    fun restore(batch: List<UIMessagePart>) {
        // Failed attempts must not refresh old frames or reinsert a batch discarded on a session change.
        val all = inFlightUrgent + inFlightNormal
        if (batch.size != all.size || batch.indices.any { batch[it] !== all[it].part }) return
        urgentPending.addAll(0, inFlightUrgent)
        pending.addAll(0, inFlightNormal)
        inFlightUrgent = emptyList()
        inFlightNormal = emptyList()
        trim()
        trimUrgent()
    }
}
