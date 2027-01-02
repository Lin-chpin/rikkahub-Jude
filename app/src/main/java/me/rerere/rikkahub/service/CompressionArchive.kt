package me.rerere.rikkahub.service

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.model.CompressionMemoryUndoChange

// The caller holds the assistant lock until either the snapshot or its compensation is durable.
internal suspend fun commitCompressionArchive(
    write: suspend (MutableList<CompressionMemoryUndoChange>) -> Unit,
    rollback: suspend (List<CompressionMemoryUndoChange>) -> Unit,
    persist: suspend (List<CompressionMemoryUndoChange>) -> Unit,
): List<CompressionMemoryUndoChange> {
    val changes = mutableListOf<CompressionMemoryUndoChange>()
    var committed = false
    try {
        withTimeout(300_000L) { write(changes) }
        currentCoroutineContext().ensureActive()
        val snapshot = changes.toList()
        withContext(NonCancellable) {
            persist(snapshot)
            committed = true
        }
        return snapshot
    } catch (failure: Throwable) {
        if (!committed && changes.isNotEmpty()) withContext(NonCancellable) {
            try {
                rollback(changes)
            } catch (rollbackFailure: Throwable) {
                if (failure !== rollbackFailure) failure.addSuppressed(rollbackFailure)
            }
        }
        throw failure
    }
}
