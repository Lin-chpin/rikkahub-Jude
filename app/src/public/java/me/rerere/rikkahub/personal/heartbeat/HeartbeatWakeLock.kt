package me.rerere.rikkahub.personal.heartbeat

import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue.BooleanValue

/** Each start owns a separate lock. A stale or busy start must never shorten an active job's lease. */
internal class HeartbeatWakeLock(
    private val acquire: (Long) -> Unit,
    private val held: () -> Boolean,
    private val releaseLock: () -> Unit,
    private val screenInteractive: Boolean? = null,
) {
    private var closed = false

    @Synchronized
    private fun renew(timeoutMs: Long) {
        if (closed) return
        val acquired = try {
            acquire(timeoutMs)
            held()
        } catch (_: RuntimeException) {
            false
        }
        DiagnosticLogStore.record(DiagnosticEventKind.HEARTBEAT, buildMap {
            screenInteractive?.let { put(DiagnosticField.SCREEN_INTERACTIVE, BooleanValue(it)) }
            put(DiagnosticField.WAKELOCK_ACQUIRED, BooleanValue(acquired))
        })
    }

    fun acquireForRun(runTimeoutMs: Long) = renew(runTimeoutMs + 30_000L)

    fun acquireForHandoff(timeoutMs: Long = HANDOFF_TIMEOUT_MS) = apply { renew(timeoutMs) }

    @Synchronized
    fun release() {
        if (closed) return
        closed = true
        try {
            if (held()) releaseLock()
        } catch (_: RuntimeException) {
            // The platform timeout remains armed even if the service is gone.
        }
    }

    fun dispatch(start: (Long) -> Boolean) {
        val token = synchronized(pending) {
            // A successful start can still be dropped before onStartCommand.
            pending.values.removeAll { !it.held() }
            (++generation).also { pending[it] = this }
        }
        var accepted = false
        try {
            accepted = start(token)
            check(accepted) { "Heartbeat service unavailable" }
        } finally {
            if (!accepted) takeHandoff(token)?.release()
        }
    }

    fun launch(scope: CoroutineScope, run: suspend () -> Unit): Job = scope.launch {
        try {
            run()
        } finally {
            release()
        }
    }.also { job ->
        // A scope cancelled before the IO dispatcher starts the block skips its finally.
        job.invokeOnCompletion { release() }
    }

    companion object {
        private const val HANDOFF_TIMEOUT_MS = 45_000L
        private val pending = mutableMapOf<Long, HeartbeatWakeLock>()
        // A start queued by a previous process must not claim a fresh process's first token.
        private var generation = System.nanoTime()

        fun takeHandoff(token: Long): HeartbeatWakeLock? = synchronized(pending) { pending.remove(token) }

        fun acquireForHandoff(context: Context, timeoutMs: Long = HANDOFF_TIMEOUT_MS): HeartbeatWakeLock =
            create(context).acquireForHandoff(timeoutMs)

        fun create(context: Context): HeartbeatWakeLock {
            val power = context.applicationContext.getSystemService(PowerManager::class.java)
            val lock = runCatching {
                power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RikkaHub:Heartbeat").apply {
                    setReferenceCounted(false)
                }
            }.getOrNull()
            return HeartbeatWakeLock(
                acquire = { lock?.acquire(it) },
                held = { lock?.isHeld == true },
                releaseLock = { lock?.release() },
                screenInteractive = runCatching { power.isInteractive }.getOrNull(),
            )
        }
    }
}
