package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.service.StorageBusyException
import java.util.concurrent.atomic.AtomicInteger

/** Readers may generate concurrently. Maintenance takes exclusive admission only when idle. */
internal class GenerationMaintenanceGate {
    private val admission = Mutex()
    private val active = AtomicInteger()

    fun <T> track(source: Flow<T>): Flow<T> = flow {
        admission.withLock { active.incrementAndGet() }
        try {
            emitAll(source)
        } finally {
            active.decrementAndGet()
        }
    }

    suspend fun <T> whileIdle(block: suspend () -> T): T = admission.withLock {
        if (active.get() != 0) throw StorageBusyException()
        block()
    }
}
