package me.rerere.rikkahub.data.files

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// The Room transaction writes the marker with the new index. A process death between
// directory renames and commit can therefore be resolved without guessing from file sizes.
internal class ManagedFileRestore(
    private val root: File,
    private val folders: Set<String>,
    private val committed: suspend (String) -> Boolean,
    private val forget: suspend (String) -> Unit,
) {
    private val mutex = Mutex()
    private val pending get() = root.resolve(".managed-restore")

    suspend fun recover(applySettings: suspend (String) -> Unit) = mutex.withLock { finishPending(applySettings) }

    suspend fun replace(
        stage: suspend (File) -> Unit,
        settings: String,
        applySettings: suspend (String) -> Unit,
        commit: suspend (String) -> Unit,
    ) = mutex.withLock {
        finishPending(applySettings)
        val temp = Files.createTempDirectory(root.toPath(), ".managed-stage-").toFile()
        try {
            val payload = temp.resolve("new")
            folders.forEach { check(payload.resolve(it).mkdirs()) }
            stage(payload)
            val token = temp.name
            temp.resolve("token").writeText(token)
            temp.resolve("settings").outputStream().use {
                it.write(settings.toByteArray())
                it.fd.sync()
            }
            check(temp.resolve("old").mkdir())
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                move(temp, pending)
                try {
                    for (folder in folders) {
                        val target = root.resolve(folder)
                        if (target.exists()) move(target, pending.resolve("old/$folder"))
                        move(pending.resolve("new/$folder"), target)
                    }
                    commit(token)
                } catch (failure: Throwable) {
                    try {
                        finishPending(applySettings)
                    } catch (cleanup: Throwable) {
                        failure.addSuppressed(cleanup)
                    }
                    throw failure
                }
                finishPending(applySettings)
            }
        } finally {
            temp.deleteRecursively()
        }
    }

    private suspend fun finishPending(applySettings: suspend (String) -> Unit) {
        if (!pending.exists()) return
        val token = pending.resolve("token").readText()
        val installed = committed(token)
        if (installed) {
            // DataStore cannot join the Room transaction. Replay its idempotent write before cleanup.
            applySettings(pending.resolve("settings").readText())
        } else {
            for (folder in folders) {
                val target = root.resolve(folder)
                val original = pending.resolve("old/$folder")
                val staged = pending.resolve("new/$folder")
                // Moving the new tree back also records rollback progress across another restart.
                if (!staged.exists() && target.exists()) move(target, staged)
                if (original.exists()) move(original, target)
            }
        }
        val done = root.resolve(".managed-done-" + java.util.UUID.randomUUID())
        move(pending, done)
        done.deleteRecursively()
        if (installed) forget(token)
    }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
    }
}
