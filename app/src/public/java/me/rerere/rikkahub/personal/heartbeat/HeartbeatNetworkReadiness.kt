package me.rerere.rikkahub.personal.heartbeat

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal fun heartbeatNetworkWaitMillis(deadline: TimeMark): Long =
    ((-deadline.elapsedNow()).inWholeMilliseconds - 10_000L).coerceIn(0L, 8_000L)

internal class HeartbeatNetworkReadiness(
    private val ready: () -> Boolean,
    private val subscribe: (onReady: () -> Unit) -> AutoCloseable,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    suspend fun awaitNetwork(deadline: TimeMark): Long {
        if (heartbeatNetworkWaitMillis(deadline) == 0L) return 0
        var started: TimeMark? = null
        try {
            if (ready()) return 0
            started = clock.markNow()
            withTimeoutOrNull(heartbeatNetworkWaitMillis(deadline)) {
                val available = CompletableDeferred<Unit>()
                subscribe { available.complete(Unit) }.use {
                    // The default network (including a VPN) can change while registering.
                    if (!ready()) available.await()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            // Missing network access or a callback limit shouldn't prevent a model request.
        }
        return started?.elapsedNow()?.inWholeMilliseconds ?: 0L
    }

    companion object {
        fun forContext(context: Context): HeartbeatNetworkReadiness {
            val manager by lazy { requireNotNull(context.getSystemService(ConnectivityManager::class.java)) }
            return HeartbeatNetworkReadiness(
                ready = {
                    manager.activeNetwork?.let { manager.getNetworkCapabilities(it) }
                        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                },
                subscribe = { onReady ->
                    val callback = object : ConnectivityManager.NetworkCallback() {
                        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) onReady()
                        }
                    }
                    manager.registerDefaultNetworkCallback(callback)
                    AutoCloseable { manager.unregisterNetworkCallback(callback) }
                },
            )
        }
    }
}
