package me.rerere.rikkahub.personal.heartbeat

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import me.rerere.rikkahub.data.repository.HistoryReadStats

/** One lease per inference batch. Polling ticks and foreground write waits never renew it. */
internal class McpPollingWakeLock(
    acquire: (Long) -> Unit,
    private val held: () -> Boolean,
    private val release: () -> Unit,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val uptime: () -> Long = SystemClock::uptimeMillis,
    private val report: (String) -> Unit = { Log.i("McpPolling", it) },
) : Closeable {
    val history = HistoryReadStats()
    private val start = elapsed()
    private val startUptime = uptime()
    private var trigger = start
    private var queuedMs = 0L
    private var contextMs = 0L
    private var guardMs = 0L
    private var guards = 0
    private var modelStart: Long? = null
    private var modelMs = 0L
    private var models = 0
    private var toolMs = 0L
    private var tools = 0
    private var closed = false
    private val acquired = try {
        acquire(210_000L)
        held()
    } catch (_: RuntimeException) {
        false
    }

    fun triggered(at: Long, queuedAt: Long) {
        trigger = at
        queuedMs = (at - queuedAt).coerceAtLeast(0L)
    }

    fun modelStarted() {
        modelStart = elapsed()
        models++
    }

    fun modelFinished() {
        modelStart?.let { modelMs += elapsed() - it }
        modelStart = null
    }

    suspend fun <T> measureTool(call: suspend () -> T): T {
        val before = elapsed()
        try {
            return call()
        } finally {
            tools++
            toolMs += elapsed() - before
        }
    }

    suspend fun <T> readContext(load: suspend () -> T): T {
        val before = elapsed()
        try {
            return load()
        } finally {
            contextMs = elapsed() - before
        }
    }

    suspend fun <T> readGuard(load: suspend () -> T): T {
        val before = elapsed()
        try {
            return load()
        } finally {
            guards++
            guardMs += elapsed() - before
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        modelFinished()
        var heldAtEnd = false
        var released = false
        try {
            heldAtEnd = held()
            if (heldAtEnd) {
                release()
                released = true
            }
        } catch (_: RuntimeException) {
            // The platform timeout still bounds the lease if the power service becomes unavailable.
        }
        val duration = elapsed() - start
        val awake = uptime() - startUptime
        report("inference elapsedMs=$duration uptimeMs=$awake sleepMs=${(duration - awake).coerceAtLeast(0)} " +
            "contextMs=$contextMs guardMs=$guardMs guards=$guards " +
            "fullLoads=${history.fullLoads} rows=${history.rows} dbMs=${history.dbNanos / 1_000_000} " +
            "jsonMs=${history.decodeNanos / 1_000_000} " +
            "trigger=$trigger queuedMs=$queuedMs dispatchMs=${start - trigger} " +
            "models=$models modelMs=$modelMs tools=$tools toolMs=$toolMs " +
            "acquired=$acquired heldAtEnd=$heldAtEnd released=$released")
    }

    companion object {
        fun acquire(context: Context): McpPollingWakeLock {
            val lock = try {
                context.applicationContext.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RikkaHub:McpPolling")
                    ?.apply { setReferenceCounted(false) }
            } catch (_: RuntimeException) {
                null
            }
            return McpPollingWakeLock(
                acquire = { lock?.acquire(it) },
                held = { lock?.isHeld == true },
                release = { lock?.release() },
            )
        }
    }
}
