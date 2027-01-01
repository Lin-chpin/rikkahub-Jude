package me.rerere.rikkahub.personal.heartbeat

import android.app.Application
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject
import me.rerere.common.android.McpSessionEndReason
import me.rerere.rikkahub.data.ai.mcp.McpPollingMeta
import me.rerere.rikkahub.data.mcp.McpTaskControl
import me.rerere.rikkahub.data.ai.DiagnosticConversationTags
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpToolCallResult
import me.rerere.rikkahub.data.ai.mcp.McpWindowActivation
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

// Always drain the old writer before closing the card, including when the parent scope is cancelled.
internal suspend fun closePollingSession(
    session: PollingSession?,
    running: Job?,
    finish: suspend (Uuid, String) -> Unit,
) = withContext(NonCancellable) {
    running?.cancelAndJoin()
    if (session != null && session.cardSaved) {
        session.boundConversationId?.let { window -> runCatching { finish(window, session.taskId) } }
    }
}


internal suspend fun runUntilManualEnd(
    queue: McpPollingCoordinator,
    onEnd: suspend (PollingSession) -> Unit,
    onStopping: () -> Unit = {},
    poll: suspend () -> Unit,
): Boolean {
    var stopped: PollingSession? = null
    try {
        coroutineScope {
            val loop = coroutineContext.job
            val unsubscribe = McpTaskControl.listen { window, taskId ->
                val current = queue.session
                if (current != null && current.boundConversationId == window &&
                    current.taskId == taskId && loop.isActive
                ) {
                    current.manuallyEnded = true
                    stopped = current
                    onStopping()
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
            queue.stopUntilNextSession()
            withContext(NonCancellable) { onEnd(previous) }
        }
        return true
    }
}

internal class PollBinding(val initial: ActivatedPollTarget, private val clear: (Uuid, Long) -> Unit) {
    private var sequence = initial.activationSequence
    @Volatile var endReason: McpSessionEndReason? = null
        private set
    @Volatile var stopReason: String? = null
        private set

    @Synchronized fun renew(next: ActivatedPollTarget): Boolean {
        if (stopReason != null || next.conversationId != initial.conversationId || next.target != initial.target) return false
        sequence = next.activationSequence
        return true
    }

    // Freeze the sequence before draining writers. A new call during cleanup owns a new loop.
    @Synchronized fun stop(reason: String = "window_unbound", end: McpSessionEndReason? = null) {
        if (stopReason != null) return
        endReason = end
        stopReason = reason
        clear(initial.target.server, sequence)
    }
}

internal class PollingJobs(private val clear: (Uuid, Long) -> Unit) {
    private data class Running(val binding: PollBinding, val job: Job)
    private val sessions = mutableMapOf<PollTarget, Running>()

    suspend fun reconcile(
        selected: List<ActivatedPollTarget>,
        current: (ActivatedPollTarget) -> Boolean,
        launch: (PollBinding) -> Job,
    ) {
        val desired = selected.associateBy { it.target }
        for ((target, running) in sessions.toMap()) {
            val next = desired[target]
            if (next != null && running.job.isActive && running.binding.renew(next)) continue
            running.binding.stop(if (next == null) "bound_window_invalid" else "window_unbound")
            running.job.cancelAndJoin()
            sessions.remove(target)
        }
        // A call or a revocation can arrive while the previous window is closing.
        for (next in selected) if (next.target !in sessions && current(next)) {
            val binding = PollBinding(next, clear)
            sessions[next.target] = Running(binding, launch(binding))
        }
    }
}

private data class PendingTick(
    val token: Any,
    val activity: McpWindowActivation?,
    val started: Long,
    val job: Deferred<Result<McpToolCallResult?>>,
)

internal class RunningPoll(
    val attempt: PollAttempt,
    val started: Long,
    val job: Deferred<Pair<PollResult, Long>>,
) {
    suspend fun yieldToUser(queue: McpPollingCoordinator): Boolean {
        if (queue.urgentCount == 0 || job.isCompleted || !attempt.preempt()) return false
        job.cancelAndJoin()
        // Keep the original timestamps. A delayed retry must not make an old frame current again.
        queue.restore(attempt.batch.parts)
        return true
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun awaitPollingChange(tick: Job?, inference: Job?, waitMs: Long) {
    select<Unit> {
        if (tick != null) tick.onJoin { }
        if (inference != null) inference.onJoin { }
        onTimeout(waitMs) { }
    }
}

internal class McpBackgroundPollingRunner(private val app: Application) {
    private val manager by lazy { GlobalContext.get().get<McpManager>() }
    private val settings by lazy { GlobalContext.get().get<SettingsStore>() }
    private val pauses by lazy { McpPollingPause(app.getSharedPreferences("mcp_poll_sessions", Context.MODE_PRIVATE)) }
    private val jobs by lazy { PollingJobs(manager::clearManualActivation) }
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
                try {
                    combine(settings.settingsFlow, manager.connectionTokens, manager.manualToolActivity) { _, _, _ -> Unit }
                        .collect { if (!settings.settingsFlow.value.init) reconcile(this) }
                } finally {
                    manager.setKeepAliveServers(emptySet())
                }
            }
        }
    }

    private suspend fun reconcile(scope: CoroutineScope) {
        val state = settings.settingsFlow.value
        val activity = manager.manualToolActivity.value
        val selected = pauses.select(state, manager.connectionTokens.value, activity)
        // Do not save calls to a disabled or non-polling server for a future settings change.
        val eligible = pollTargets(state).mapTo(mutableSetOf()) { it.server }
        activity.forEach { (server, activation) ->
            if (server !in eligible) manager.clearManualActivation(server, activation.sequence)
        }
        manager.setKeepAliveServers(selected.mapTo(mutableSetOf()) { it.target.server })
        jobs.reconcile(selected, current = { next ->
            manager.manualToolActivity.value[next.target.server]?.sequence == next.activationSequence &&
                next.target in pollTargets(settings.settingsFlow.value)
        }) { binding ->
            scope.launch(Dispatchers.IO) { runTarget(binding) }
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

    private suspend fun runTarget(binding: PollBinding) {
        val (target, id) = binding.initial
        val queue = McpPollingCoordinator(System.currentTimeMillis())
        val stats = PollStats(target, queue, DiagnosticConversationTags(app)::tag)
        val inference = McpPollingInference()
        stats.event("started", conversationId = id)
        try {
            runUntilManualEnd(queue, onEnd = { previous ->
                closePollingSession(previous, null, inference::finish)
            }, onStopping = {
                binding.stop(end = McpSessionEndReason.MANUAL_END)
            }) {
                loop(binding, queue, stats, inference)
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (binding.stopReason == null) stats.event("tick_failed", error = error)
        } finally {
            binding.stop()
            withContext(NonCancellable) {
                setWatching(target, false)
                closePollingSession(queue.session, null, inference::finish)
                // Event snapshots traverse the queue. Wait for the loop and its writers to exit.
                binding.endReason?.let { end ->
                    val stage = if (end == McpSessionEndReason.EXPIRED_3H) "watch_expired" else "watch_session_reset"
                    stats.event(stage, endReason = end)
                }
                stats.event("stopped", binding.stopReason)
            }
        }
    }

    private suspend fun loop(
        binding: PollBinding,
        queue: McpPollingCoordinator,
        stats: PollStats,
        inference: McpPollingInference,
    ): Unit = coroutineScope {
        val (target, id) = binding.initial
        val job = currentCoroutineContext().job
        fun sessionActive() = job.isActive && binding.stopReason == null &&
            manager.manualToolActivity.value[target.server]?.conversationId == id &&
            System.currentTimeMillis() < queue.deadline
        fun stop(reason: String, end: McpSessionEndReason? = null): Nothing {
            binding.stop(reason, end)
            job.cancel()
            throw CancellationException(reason)
        }
        fun checkDeadline() {
            val now = System.currentTimeMillis()
            if (now >= queue.deadline) {
                if (queue.expired(now)) stop("expired_3h", McpSessionEndReason.EXPIRED_3H)
                stop("window_unbound", McpSessionEndReason.IDLE_15M)
            }
        }
        launch {
            inference.awaitInvalidation(target, id)
            stop("bound_window_invalid")
        }
        var nextTick = 0L
        var tick: PendingTick? = null
        var running: RunningPoll? = null

        while (true) {
            ensureActive()
            checkDeadline()
            val completedTick = tick
            if (completedTick?.job?.isCompleted == true) {
                tick = null
                val activity = completedTick.activity
                try {
                    val result = completedTick.job.await().getOrThrow() ?: stop("bound_window_invalid")
                    checkDeadline()
                    if (McpPollingMeta(result.meta).sessionEnded) stop("window_unbound", McpSessionEndReason.MCP_SESSION_ENDED)
                    val previous = queue.session
                    val has = queue.accept(result.meta, result.parts, System.currentTimeMillis(), SystemClock.elapsedRealtime())
                    queue.session?.bind(id)
                    if (previous != null && previous !== queue.session) {
                        closePollingSession(previous, running?.job, inference::finish)
                        running = null
                        stats.event("watch_session_reset", endReason = McpSessionEndReason.SESSION_SWITCHED)
                    }
                    stats.event(if (has) "tick_buffered" else "tick_skipped", has = has, meta = result.meta != null)
                    val active = running
                    if (active?.yieldToUser(queue) == true) {
                        stats.inferenceFinished(active.started, "preempted")
                        running = null
                    }
                } catch (error: Exception) {
                    ensureActive()
                    queue.failed(pollingErrorCategory(error))
                    stats.event("tick_failed", error = error)
                    if (queue.failures >= 20) {
                        withContext(Dispatchers.Main.immediate) {
                            if (activity != null && manager.manualToolActivity.value[target.server] == activity &&
                                activity.conversationId == id) {
                                pauses.pause(target.server, completedTick.token, activity.sequence)
                                binding.stop("consecutive_failures")
                            } else {
                                // A successful manual call superseded this failing request.
                                queue.clearFailures()
                            }
                        }
                        if (binding.stopReason != null) stop("consecutive_failures")
                    }
                }
                stats.tickFinished(completedTick.started)
                checkDeadline()
                setWatching(target, queue.hasMaterial || queue.hasPendingWork)
                nextTick = SystemClock.elapsedRealtime() + queue.backoffPollSec * 1000
            }
            val completed = running
            if (completed?.job?.isCompleted == true) {
                val (outcome, finishedAt) = completed.job.await()
                stats.event(queue.finishInference(outcome, completed.attempt.batch.parts, finishedAt, completed.attempt.sent))
                stats.inferenceFinished(completed.started, outcome.name)
                setWatching(target, queue.hasMaterial || queue.hasPendingWork)
                running = null
            }
            // Only the network call runs independently. This loop remains the sole owner of queue transitions.
            if (tick == null && SystemClock.elapsedRealtime() >= nextTick) {
                tick = PendingTick(
                    manager.connectionToken(target.server), manager.manualToolActivity.value[target.server],
                    SystemClock.elapsedRealtime(), async {
                        try {
                            val assistant = inference.pollingAssistant(target, id) ?: return@async Result.success(null)
                            val result = withTimeoutOrNull((queue.deadline - System.currentTimeMillis()).coerceAtMost(45000L)) {
                                manager.callToolWithMeta(target.server, target.tool, JsonObject(emptyMap()),
                                    suppressContentLogs = true, temporaryImages = true, polling = true,
                                    backgroundAssistantId = assistant, sessionActive = { sessionActive() })
                            } ?: throw java.net.SocketTimeoutException()
                            Result.success(result)
                        } catch (error: Exception) {
                            ensureActive()
                            Result.failure(error)
                        }
                    },
                )
            }
            if (running == null && tick?.job?.isCompleted != true && queue.ready(System.currentTimeMillis())) {
                val session = queue.session ?: continue
                if (inference.validateBoundConversation(target, id) == null) stop("bound_window_invalid")
                if (inference.idle(id) && sessionActive()) {
                    val taken = queue.takeBatch(System.currentTimeMillis(), true) ?: continue
                    val attempt = PollAttempt(taken)
                    val started = SystemClock.elapsedRealtime()
                    stats.event("inference_triggered", conversationId = id, urgent = taken.hasUrgent)
                    val request = async {
                        val outcome = try {
                            inference.run(target, id, attempt, session, stats, started) {
                                queue.session === session && sessionActive()
                            }
                        } catch (error: Exception) {
                            ensureActive()
                            PollResult.FAILED
                        }
                        outcome to System.currentTimeMillis()
                    }
                    request.invokeOnCompletion { stats.workerFinished(started, it != null) }
                    running = RunningPoll(attempt, started, request)
                }
            }
            val waitMs = if (tick != null) 1_000L else (nextTick - SystemClock.elapsedRealtime()).coerceIn(0L, 1_000L)
            awaitPollingChange(tick?.job, running?.job, minOf(queue.deadline - System.currentTimeMillis(), waitMs))
        }
    }
}
