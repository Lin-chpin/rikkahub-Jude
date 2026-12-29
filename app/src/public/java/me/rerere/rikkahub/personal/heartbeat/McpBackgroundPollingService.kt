package me.rerere.rikkahub.personal.heartbeat

import android.app.Application
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.McpSessionEndReason
import me.rerere.rikkahub.data.ai.mcp.McpPollingMeta
import me.rerere.rikkahub.data.mcp.McpTaskControl
import me.rerere.rikkahub.data.ai.DiagnosticConversationTags
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

internal data class PollTarget(val server: Uuid, val tool: String) {
    fun enabled(settings: Settings, assistant: Uuid) =
        settings.assistants.any { it.id == assistant && server in it.mcpServers } &&
            settings.mcpServers.any { entry ->
                entry.id == server && entry.commonOptions.enable && entry.commonOptions.tools.any {
                    it.name == tool && it.pollTool && it.enable && !it.needsApproval
                }
            }

    fun sessionActive(targets: Collection<PollTarget>) = targets.any { it.server == server && it.tool == tool }
}

internal fun pollTargets(settings: Settings): List<PollTarget> =
    settings.mcpServers.mapNotNull { server ->
        if (!server.commonOptions.enable || settings.assistants.none { server.id in it.mcpServers }) {
            return@mapNotNull null
        }
        val tool = server.commonOptions.tools.firstOrNull { it.enable && it.pollTool && !it.needsApproval }
            ?: return@mapNotNull null
        PollTarget(server.id, tool.name)
    }

// Always drain the old writer before closing cards, including when the parent scope is cancelled.
internal suspend fun closePollingSession(
    session: PollingSession?,
    running: Job?,
    finish: suspend (Uuid, String) -> Unit,
) = withContext(NonCancellable) {
    running?.cancelAndJoin()
    if (session != null) {
        for (window in session.windows) {
            // One deleted or unavailable window must not strand the other cards.
            runCatching { finish(window, session.taskId) }
        }
    }
}

// Cancel only the current polling loop. Its supervisor keeps probing for a different session.
internal suspend fun runUntilManualEnd(
    queue: McpPollingCoordinator,
    onEnd: suspend (PollingSession) -> Unit,
    poll: suspend () -> Unit,
): Boolean {
    var stopped: PollingSession? = null
    try {
        coroutineScope {
            val loop = coroutineContext.job
            val unsubscribe = McpTaskControl.listen { taskId ->
                val current = queue.session
                if (current != null && current.taskId == taskId && loop.isActive) {
                    current.manuallyEnded = true
                    stopped = current
                    loop.cancel()
                }
            }
            try {
                poll()
            } finally {
                unsubscribe()
            }
        }
        return false
    } catch (error: CancellationException) {
        currentCoroutineContext().ensureActive()
        val previous = stopped ?: throw error
        if (queue.session === previous) {
            queue.endManually()
            withContext(NonCancellable) { onEnd(previous) }
        }
        return true
    }
}

internal class McpBackgroundPollingRunner(private val app: Application) {
    private val manager by lazy { GlobalContext.get().get<McpManager>() }
    private val settings by lazy { GlobalContext.get().get<SettingsStore>() }
    private val pauses by lazy { McpPollingPause(app.getSharedPreferences("mcp_poll_sessions", Context.MODE_PRIVATE)) }
    private val sessions = mutableMapOf<PollTarget, Job>()
    private val refresh = MutableStateFlow(0L)
    private val retiring = mutableSetOf<PollTarget>()
    private val watching = mutableSetOf<PollTarget>()

    fun observe(scope: CoroutineScope) {
        scope.launch {
            pauses.coldStart()
            withContext(Dispatchers.Main.immediate) {
                launch {
                    me.rerere.rikkahub.service.UsageReminderService.foreground.collect {
                        retryKeepAlive()
                    }
                }
                combine(settings.settingsFlow, manager.connectionTokens, manager.manualToolActivity, refresh) { state, _, _, _ -> state }
                    .collect { state ->
                        if (!state.init) reconcile(this, state)
                    }
            }
        }
    }

    private suspend fun reconcile(scope: CoroutineScope, state: Settings) {
        val selected = pauses.select(state, sessions.keys.toList(),
            manager.connectionTokens.value, manager.manualToolActivity.value)
        for (target in sessions.keys.toList()) {
            val job = sessions.getValue(target)
            if (retiring.remove(target) || target !in selected || job.isCompleted) {
                sessions.remove(target)
                job.cancelAndJoin()
            }
        }
        manager.setKeepAliveServers(selected.mapTo(mutableSetOf()) { it.server })
        for (target in selected) if (target !in sessions) {
            sessions[target] = scope.launch(Dispatchers.IO) { runTarget(target) }
        }
    }

    fun retryKeepAlive() {
        HeartbeatForegroundService.watch(app, watching.isNotEmpty())
    }

    private suspend fun setWatching(target: PollTarget, active: Boolean) {
        withContext(Dispatchers.Main.immediate) {
            if (if (active) watching.add(target) else watching.remove(target)) retryKeepAlive()
        }
    }

    private suspend fun runTarget(target: PollTarget) {
        val queue = McpPollingCoordinator(System.currentTimeMillis())
        val stats = PollStats(target, queue, DiagnosticConversationTags(app)::tag)
        val inference = McpPollingInference(app)
        stats.event("started")
        try {
            while (currentCoroutineContext().isActive) {
                val restart = runUntilManualEnd(queue, onEnd = { previous ->
                    setWatching(target, false)
                    stats.event("watch_session_reset", endReason = McpSessionEndReason.MANUAL_END)
                    closePollingSession(previous, null, inference::finish)
                }) {
                    while (true) {
                        try {
                            loop(target, queue, stats, inference)
                            break
                        } catch (error: Exception) {
                            currentCoroutineContext().ensureActive()
                            stats.event("tick_failed", error = error)
                            delay(30000)
                        }
                    }
                }
                if (!restart) break
            }
        } finally {
            withContext(NonCancellable) {
                closePollingSession(queue.session, null, inference::finish)
                setWatching(target, false)
                stats.event("stopped", if (queue.failures >= 20) "consecutive_failures" else "mcp_disabled")
            }
        }
    }

    private suspend fun loop(
        target: PollTarget,
        queue: McpPollingCoordinator,
        stats: PollStats,
        inference: McpPollingInference,
    ) = coroutineScope {
        val job = currentCoroutineContext().job
        fun sessionActive() = job.isActive && !queue.expired(System.currentTimeMillis())
        var nextTick = 0L
        var running: Deferred<Pair<PollResult, Long>>? = null
        var batch = emptyList<UIMessagePart>()
        suspend fun close(previous: PollingSession, event: String, endReason: McpSessionEndReason) = withContext(NonCancellable) {
            closePollingSession(previous, running, inference::finish)
            running = null
            batch = emptyList()
            setWatching(target, false)
            stats.event(event, endReason = endReason)
        }

        suspend fun advance(now: Long) {
            val previous = queue.session
            if (queue.resetIfIdle(now)) {
                if (previous != null) close(previous, "watch_session_reset", McpSessionEndReason.IDLE_15M)
            } else if (previous != null && queue.expired(now)) {
                queue.discardExpiredBatch()
                close(previous, "watch_expired", McpSessionEndReason.EXPIRED_3H)
            }
        }

        while (true) {
            ensureActive()
            advance(System.currentTimeMillis())
            val completed = running
            if (completed?.isCompleted == true) {
                val (outcome, finishedAt) = completed.await()
                stats.event(queue.finishInference(outcome, batch, finishedAt))
                running = null
                batch = emptyList()
            }
            if (SystemClock.elapsedRealtime() >= nextTick) {
                val token = manager.connectionToken(target.server)
                val activity = manager.manualToolActivity.value[target.server]
                try {
                    val assistant = inference.pollingAssistant(target.server)
                    if (assistant == null) {
                        delay(1000)
                        continue
                    }
                    val result = withTimeoutOrNull(45000) {
                        manager.callToolWithMeta(target.server, target.tool, JsonObject(emptyMap()),
                            suppressContentLogs = true, temporaryImages = true, polling = true,
                            backgroundAssistantId = assistant, sessionActive = { job.isActive })
                    } ?: throw java.net.SocketTimeoutException()
                    val now = System.currentTimeMillis()
                    advance(now)
                    val previous = queue.session
                    val has = queue.accept(result.meta, result.parts, now)
                    if (previous != null && previous !== queue.session) {
                        val reason = if (McpPollingMeta(result.meta).sessionEnded) McpSessionEndReason.MCP_SESSION_ENDED
                            else McpSessionEndReason.SESSION_SWITCHED
                        close(previous, "watch_session_reset", reason)
                    }
                    stats.event(if (has) "tick_buffered" else "tick_skipped", has = has, meta = result.meta != null)
                } catch (error: Exception) {
                    ensureActive()
                    queue.failed(pollingErrorCategory(error))
                    stats.event("tick_failed", error = error)
                    if (queue.failures >= 20) {
                        running?.cancelAndJoin()
                        running = null
                        batch = emptyList()
                        val paused = withContext(Dispatchers.Main.immediate) {
                            val current = manager.connectionTokens.value[target.server]
                            if ((current != null && current !== token) || manager.manualToolActivity.value[target.server] != activity) {
                                false
                            } else {
                                pauses.pause(target.server, token, activity)
                                retiring.add(target)
                                refresh.value++
                                true
                            }
                        }
                        if (paused) return@coroutineScope
                        queue.clearFailures()
                    }
                }
                advance(System.currentTimeMillis())
                setWatching(target, queue.hasMaterial || queue.hasPendingWork)
                nextTick = SystemClock.elapsedRealtime() + queue.backoffPollSec * 1000
            }
            if (running == null && queue.ready(System.currentTimeMillis())) {
                val id = try {
                    inference.resolveActiveConversation(target.server)
                } catch (error: Exception) {
                    ensureActive()
                    stats.event("inference_failed", error = error)
                    null
                }
                if (id != null && inference.idle(id) && sessionActive()) {
                    val session = queue.session ?: continue
                    val taken = queue.takeBatch(System.currentTimeMillis(), true) ?: continue
                    batch = taken.parts
                    stats.event("inference_triggered", conversationId = id, urgent = taken.hasUrgent)
                    running = async {
                        val outcome = try {
                            withTimeoutOrNull(180000) {
                                inference.run(target, id, taken, session, stats) {
                                    queue.session === session && sessionActive()
                                }
                            } ?: PollResult.FAILED
                        } catch (error: Exception) {
                            ensureActive()
                            PollResult.FAILED
                        }
                        outcome to System.currentTimeMillis()
                    }
                }
            }
            delay((nextTick - SystemClock.elapsedRealtime()).coerceIn(100L, 1000L))
        }
    }
}
