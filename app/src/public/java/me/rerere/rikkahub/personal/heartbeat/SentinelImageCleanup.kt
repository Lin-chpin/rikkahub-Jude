package me.rerere.rikkahub.personal.heartbeat

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.repository.withoutLegacySentinelImageReferences
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File

private const val PREFERENCES_NAME = "sentinel_image_cleanup"
private const val CLEANUP_COMPLETE_KEY = "legacy_sentinel_images_removed_v1"
private const val TAG = "SentinelImageCleanup"

/** Removes old shared-folder evidence only after its persisted message references are repaired. */
internal suspend fun cleanupLegacySentinelImages(context: Context, database: AppDatabase) {
    val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    runLegacySentinelImageCleanupOnce(
        isComplete = { preferences.getBoolean(CLEANUP_COMPLETE_KEY, false) },
        cleanReferences = {
            database.withTransaction {
                val messageNodes = database.messageNodeDao()
                val changed = messageNodes.getLegacySentinelImageCandidates()
                    .mapNotNull(::sanitizeLegacySentinelMessageNode)
                if (changed.isNotEmpty()) messageNodes.updateAll(changed)
            }
        },
        deleteFiles = { deleteLegacySentinelFiles(context.filesDir.resolve("images")) },
        markComplete = { preferences.edit().putBoolean(CLEANUP_COMPLETE_KEY, true).commit() },
    ).also { completed ->
        if (!completed && !preferences.getBoolean(CLEANUP_COMPLETE_KEY, false)) {
            Log.w(TAG, "Legacy cleanup did not complete; it will retry on a later startup")
        }
    }
}

internal suspend fun runLegacySentinelImageCleanupOnce(
    isComplete: () -> Boolean,
    cleanReferences: suspend () -> Unit,
    deleteFiles: suspend () -> Boolean,
    markComplete: () -> Boolean,
): Boolean {
    if (isComplete()) return false
    cleanReferences()
    if (!deleteFiles()) return false
    return markComplete()
}

internal suspend fun deleteLegacySentinelFiles(imagesDirectory: File): Boolean = withContext(Dispatchers.IO) {
    if (!imagesDirectory.exists()) return@withContext true
    if (!imagesDirectory.isDirectory) return@withContext false
    val files = imagesDirectory.listFiles() ?: return@withContext false
    var complete = true
    files.asSequence()
        .filter { it.isFile && it.name.startsWith("sentinel-", ignoreCase = true) }
        .forEach { file ->
            if (!file.delete() && file.exists()) complete = false
        }
    complete
}

internal fun sanitizeLegacySentinelMessageNode(node: MessageNodeEntity): MessageNodeEntity? {
    val messages = JsonInstant.decodeFromString<List<UIMessage>>(node.messages)
    val sanitized = messages.map(UIMessage::withoutLegacySentinelImageReferences)
    return node.takeIf { sanitized != messages }
        ?.copy(messages = JsonInstant.encodeToString(sanitized))
}
