package me.rerere.rikkahub.service

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal data class TranslationTarget(val conversation: Uuid, val message: Uuid, val part: String)

internal class TranslationRequests {
    private val active = ConcurrentHashMap.newKeySet<TranslationTarget>()

    // Keep ownership through cleanup. A retry cannot publish text that the old request would erase.
    suspend fun run(
        target: TranslationTarget,
        clear: suspend () -> Unit,
        translate: suspend (started: () -> Unit) -> Unit,
    ) {
        if (!active.add(target)) return
        var published = false
        try {
            translate { published = true }
        } catch (failure: Exception) {
            if (published) withContext(NonCancellable) {
                try {
                    clear()
                } catch (cleanup: Exception) {
                    if (cleanup is CancellationException && failure !is CancellationException) throw cleanup
                    if (failure !== cleanup) failure.addSuppressed(cleanup)
                }
            }
            throw failure
        } finally {
            active.remove(target)
        }
    }
}
