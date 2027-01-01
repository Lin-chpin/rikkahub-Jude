package me.rerere.rikkahub.personal.heartbeat

import android.os.SystemClock
import android.util.Log
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.rikkahub.data.mcp.McpTaskDiagnostics
import me.rerere.rikkahub.data.mcp.cacheHitPercent
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.McpSessionEndReason
import me.rerere.common.android.DiagnosticField.*
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.sanitizedMcpStopReason
import me.rerere.common.android.DiagnosticValue.*
import me.rerere.rikkahub.data.ai.ToolExecutionException
import me.rerere.rikkahub.data.ai.mcp.putMcpFailure
import kotlinx.coroutines.TimeoutCancellationException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException
import java.security.MessageDigest
import kotlin.uuid.Uuid

// Snapshots bypass DiagnosticLogStore. Keep only numbers and flags, never the record itself.
private fun sessionMetrics(record: McpTaskRecord? = null) = buildJsonObject {
    put("session_prompt_tokens", record?.promptTokens?.coerceAtLeast(0L) ?: 0L)
    put("session_cached_tokens", record?.cachedTokens?.coerceAtLeast(0L) ?: 0L)
    put("session_completion_tokens", record?.completionTokens?.coerceAtLeast(0L) ?: 0L)
    put("session_total_tokens", record?.totalTokens?.coerceAtLeast(0L) ?: 0L)
    put("session_cache_hit_pct", record?.cacheHitPercent ?: 0)
    put("session_tool_call_count", record?.toolCallCount?.coerceAtLeast(0) ?: 0)
    put("session_failed_tool_count", record?.failedToolCallCount?.coerceAtLeast(0) ?: 0)
    put("session_note_count", record?.rollingNotes?.size ?: 0)
    put("session_summary_compressed", !record?.summary.isNullOrBlank())
}

internal object McpPollingDiagnostics {
    init {
        McpTaskDiagnostics.onSummary = ::summaryFinished
    }

    fun autoResumed(trigger: String, previous: String) {
        DiagnosticLogStore.record(DiagnosticEventKind.MCP_POLLING, mapOf(
            STAGE to EnumValue("auto_resumed"),
            RESUME_TRIGGER to EnumValue(trigger),
            // A removed conversation has a stop code but isn't a permitted previous_pause_reason.
            (if (previous == "target_removed") STOP_REASON else PREVIOUS_PAUSE_REASON) to EnumValue(previous),
        ))
    }

    private data class Entry(
        val state: JsonObject,
        val taskId: String?,
        val conversationId: Uuid?,
        var metrics: JsonObject,
    ) {
        fun snapshot() = JsonObject(state + metrics)
    }

    private val entries = linkedMapOf<String, Entry>()

    @Synchronized
    fun publish(key: String, taskId: String?, conversationId: Uuid?, state: JsonObject) {
        // Keep the final bill during standby, but never show it against a different task or window.
        val previous = entries.remove(key)?.takeIf {
            (taskId == null || taskId == it.taskId) && (conversationId == null || conversationId == it.conversationId)
        }
        entries[key] = Entry(state, taskId ?: previous?.taskId, conversationId ?: previous?.conversationId,
            previous?.metrics ?: sessionMetrics())
        if (entries.size > 32) {
            val oldest = entries.entries.firstOrNull { it.value.state["active"] == JsonPrimitive(false) }
                ?: entries.entries.first()
            entries.remove(oldest.key)
        }
    }

    @Synchronized
    fun cardUpdated(key: String, conversationId: Uuid, record: McpTaskRecord) {
        val entry = entries[key] ?: return
        if (entry.taskId == record.taskId && entry.conversationId == conversationId) {
            entry.metrics = sessionMetrics(record)
        }
    }

    @Synchronized
    private fun summaryFinished(conversationId: Uuid, record: McpTaskRecord, success: Boolean) {
        val entry = entries.values.firstOrNull {
            it.taskId == record.taskId && it.conversationId == conversationId
        } ?: return
        entry.metrics = JsonObject(entry.metrics + ("session_summary_compressed" to JsonPrimitive(success)))
    }

    @Synchronized
    fun snapshot(): JsonObject {
        val snapshots = entries.values.map { it.snapshot() }
        val latest = snapshots.lastOrNull { it["active"] == JsonPrimitive(true) } ?: snapshots.lastOrNull()
        return buildJsonObject {
            put("active", false)
            put("protocol_format", "")
            put("cache_prefix_shared", false)
            sessionMetrics().forEach { (key, value) -> put(key, value) }
            put("watch_session_active", false)
            put("watch_started_at_ms", 0)
            put("memories_loaded_count", 0)
            put("successful_ticks", 0)
            put("silent_pause", false)
            put("error_category", "")
            put("pollIntervalSec", 10)
            put("backoff_poll_sec", 10)
            put("conversation_tag", "")
            put("minInferenceIntervalSec", 30)
            put("serverIdHash", "")
            put("tickToolName", "")
            put("lastStopReason", "")
            put("last_session_end_reason", "")
            put("buffered_urgent_count", 0)
            put("urgent_inference_count", 0)
            for (name in listOf("startedAtMs", "expiresAtMs", "totalTicks", "materialTicks", "skippedTicks",
                "inferenceCount", "passCount", "repliedCount", "consecutiveErrors", "lastTickAtMs", "lastInferenceAtMs")) {
                put(name, 0)
            }
            latest?.forEach { (key, value) -> put(key, value) }
            if (snapshots.size > 1) put("servers", JsonArray(snapshots))
        }
    }
}

internal fun pollingErrorCategory(error: Throwable): String? {
    val chain = generateSequence(error) { it.cause }.take(8).toList()
    return when {
        chain.any { it is ToolExecutionException && it.stage == "remote_tool" } -> "remote_tool"
        chain.any { it is ToolExecutionException && it.stage == "resolution" } -> null
        chain.any { it is SocketTimeoutException || it is TimeoutCancellationException || it is TimeoutException } -> "timeout"
        chain.any {
            (it is ToolExecutionException && it.stage == "connection") ||
                it is java.net.SocketException || it is java.net.UnknownHostException ||
                it is javax.net.ssl.SSLException || it is java.io.EOFException
        } -> "connection"
        else -> null
    }
}

internal class PollStats(
    private val target: PollTarget,
    private val queue: McpPollingCoordinator,
    private val tagConversation: (Uuid) -> String,
) {
    private val hash = MessageDigest.getInstance("SHA-256").digest(target.server.toString().toByteArray())
        .take(8).joinToString("") { "%02x".format(it) }
    private val snapshotKey = hash + MessageDigest.getInstance("SHA-256").digest(target.tool.toByteArray())
        .take(8).joinToString("") { "%02x".format(it) }
    private val protocol get() = queue.protocolFormat.takeIf { it == "generic" || it == "legacy_cinema" }
    @Volatile var memoriesLoaded = 0
    private var ticks = 0
    private var inferences = 0
    private var urgentInferences = 0
    private var passes = 0
    private var replies = 0
    private var lastTick = 0L
    private var lastSessionEndReason: McpSessionEndReason? = null
    private var errorCategory: String? = null
    @Volatile private var conversationTag: String? = null

    fun tickFinished(start: Long) {
        Log.i("McpPolling", "tick elapsedMs=${SystemClock.elapsedRealtime() - start}")
    }

    fun workerFinished(start: Long, cancelled: Boolean) {
        Log.i("McpPolling", "finished trigger=$start elapsedMs=${SystemClock.elapsedRealtime() - start} cancelled=$cancelled")
    }

    fun inferenceFinished(start: Long, outcome: String) {
        Log.i("McpPolling", "reclaimed trigger=$start elapsedMs=${SystemClock.elapsedRealtime() - start} outcome=$outcome")
    }

    fun cardUpdated(record: McpTaskRecord, conversationId: Uuid, delivered: Boolean, notificationAction: String) {
        McpPollingDiagnostics.cardUpdated(snapshotKey, conversationId, record)
        DiagnosticLogStore.record(DiagnosticEventKind.MCP_POLLING, buildMap {
            put(STAGE, EnumValue("task_card_updated"))
            put(REPLY_DELIVERED_TO_CHAT, BooleanValue(delivered))
            put(REPLY_NOTIFICATION_ACTION, EnumValue(notificationAction))
            conversationTag?.let { put(CONVERSATION_TAG, ConversationTagValue(it)) }
            put(CACHE_PREFIX_SHARED, BooleanValue(true))
            protocol?.let { put(POLL_PROTOCOL_FORMAT, EnumValue(it)) }
            put(TASK_PROMPT_TOKENS, NumberValue(record.promptTokens))
            put(TASK_CACHED_TOKENS, NumberValue(record.cachedTokens))
            put(TASK_COMPLETION_TOKENS, NumberValue(record.completionTokens))
            put(TASK_TOTAL_TOKENS, NumberValue(record.totalTokens))
            put(TASK_TOOL_CALL_COUNT, NumberValue(record.toolCallCount.toLong()))
            put(TASK_FAILED_TOOL_COUNT, NumberValue(record.failedToolCallCount.toLong()))
            put(TASK_NOTE_COUNT, NumberValue(record.rollingNotes.size.toLong()))
            put(TASK_SUMMARY_COMPRESSED, BooleanValue(!record.summary.isNullOrBlank()))
        })
    }

    fun event(
        stage: String,
        reason: String? = null,
        has: Boolean? = null,
        meta: Boolean? = null,
        error: Throwable? = null,
        conversationId: Uuid? = null,
        endReason: McpSessionEndReason? = null,
        urgent: Boolean? = null,
    ) {
        if (stage == "started" || stage == "inference_triggered") {
            // The snapshot bypasses event sanitization. Never reuse a previous target if tagging fails.
            conversationTag = conversationId?.let { id ->
                runCatching { tagConversation(id) }.getOrNull()?.takeIf { it.matches(Regex("[0-9a-f]{24}")) }
            }
        }
        when (stage) {
            "watch_session_reset", "watch_expired" -> {
                if (endReason != null) lastSessionEndReason = endReason
                memoriesLoaded = 0
            }
            "tick_buffered", "tick_skipped", "tick_failed" -> {
                errorCategory = error?.let(::pollingErrorCategory)
                ticks++
                lastTick = System.currentTimeMillis()
            }
            "inference_triggered" -> {
                memoriesLoaded = 0
                inferences++
                if (urgent == true) urgentInferences++
            }
            "inference_pass" -> passes++
            "inference_replied" -> replies++
        }
        val silent = queue.silentPause(reason)
        DiagnosticLogStore.record(DiagnosticEventKind.MCP_POLLING, buildMap {
            put(SUCCESSFUL_TICKS, NumberValue(queue.successfulTicks.toLong()))
            put(SILENT_PAUSE, BooleanValue(silent))
            errorCategory?.let { put(ERROR_CATEGORY, EnumValue(it)) }
            put(STAGE, EnumValue(stage))
            put(CACHE_PREFIX_SHARED, BooleanValue(true))
            protocol?.let { put(POLL_PROTOCOL_FORMAT, EnumValue(it)) }
            reason?.let { put(STOP_REASON, EnumValue(it)) }
            endReason?.let { put(SESSION_END_REASON, EnumValue(it.code)) }
            if (stage == "inference_triggered") {
                put(STALE_IMAGES_DROPPED, NumberValue(queue.staleImagesDropped.toLong()))
                put(URGENT_TRIGGERED, BooleanValue(urgent == true))
            }
            has?.let { put(HAS_MATERIAL, BooleanValue(it)) }
            meta?.let { put(META_PRESENT, BooleanValue(it)) }
            put(POLL_INTERVAL_SEC, NumberValue(queue.pollSeconds))
            put(BACKOFF_POLL_SEC, NumberValue(queue.backoffPollSec))
            conversationTag?.let { put(CONVERSATION_TAG, ConversationTagValue(it)) }
            put(MIN_INFERENCE_INTERVAL_SEC, NumberValue(queue.inferenceSeconds))
            put(POLL_INTERVAL_SOURCE, EnumValue(if (queue.pollConfigured) "mcp_meta" else "default"))
            put(MIN_INFERENCE_INTERVAL_SOURCE, EnumValue(if (queue.inferenceConfigured) "mcp_meta" else "default"))
            put(BUFFERED_IMAGE_COUNT, NumberValue(queue.images.toLong()))
            put(BUFFERED_TEXT_COUNT, NumberValue(queue.texts.toLong()))
            put(BUFFERED_URGENT_COUNT, NumberValue(queue.urgentCount.toLong()))
            error?.let { putMcpFailure(it) }
        })
        McpPollingDiagnostics.publish(snapshotKey, queue.taskId, conversationId, buildJsonObject {
            put("protocol_format", protocol.orEmpty())
            put("cache_prefix_shared", true)
            put("active", reason == null)
            put("serverIdHash", hash)
            put("tickToolName", if (target.tool == "open_watch_cinema_tick") target.tool else "declared_poll_tool")
            put("startedAtMs", queue.startedAt)
            put("expiresAtMs", queue.expiresAt ?: 0L)
            put("watch_session_active", reason == null && queue.activeWatchStartedAt != null && !queue.expired(System.currentTimeMillis()))
            put("watch_started_at_ms", if (reason == null) queue.activeWatchStartedAt ?: 0L else 0L)
            put("memories_loaded_count", memoriesLoaded)
            put("pollIntervalSec", queue.pollSeconds)
            put("backoff_poll_sec", queue.backoffPollSec)
            put("conversation_tag", conversationTag.orEmpty())
            put("minInferenceIntervalSec", queue.inferenceSeconds)
            put("totalTicks", ticks)
            put("materialTicks", queue.successfulTicks)
            put("skippedTicks", ticks - queue.successfulTicks)
            put("successful_ticks", queue.successfulTicks)
            put("silent_pause", silent)
            put("error_category", errorCategory.orEmpty())
            put("inferenceCount", inferences)
            put("passCount", passes)
            put("repliedCount", replies)
            put("consecutiveErrors", queue.failures)
            put("lastTickAtMs", lastTick)
            put("lastInferenceAtMs", queue.lastInference ?: 0L)
            put("lastStopReason", sanitizedMcpStopReason(reason).orEmpty())
            put("last_session_end_reason", lastSessionEndReason?.code.orEmpty())
            put("buffered_urgent_count", queue.urgentCount)
            put("urgent_inference_count", urgentInferences)
        })
    }
}

internal fun scheduleSnapshot(plans: List<HeartbeatSchedulePlan>) = buildJsonObject {
    val enabled = plans.filter { it.enabled }
    put("totalCount", plans.size)
    put("enabledCount", enabled.size)
    val current = plans.count { it.targetScope == HeartbeatSchedulePlanner.SCOPE_CURRENT_CHAT }
    put("currentChatCount", current)
    put("latestChatCount", plans.size - current)
    put("boundConversationCount", plans.count { it.boundConversationId() != null })
    put("nextWakeAtMs", enabled.flatMap { it.wakeAtMillis }.minOrNull() ?: 0L)
}
