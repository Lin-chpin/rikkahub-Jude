package me.rerere.rikkahub.service

import android.content.Context
import android.database.Cursor
import androidx.room.withTransaction
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.favorite.NodeFavoriteAdapter
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.repository.SENTINEL_CAPTURE_DIRECTORY
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.net.URLDecoder

internal data class StorageFileResult(val paths: Set<String>, val fileBytes: Long) {
    val files: Int get() = paths.size
}

private const val REFERENCES = "image_references"
private val attachmentFolders = setOf(FileFolders.UPLOAD, FileFolders.IMAGES, REFERENCES, SENTINEL_CAPTURE_DIRECTORY)
private const val FILE_GRACE_MS = 10 * 60 * 1000L

// Compare app-relative names across file: URIs, backup paths and /data/data aliases.
// Only enumerated files are deleted. Values read from user content never become filesystem targets.
internal class AttachmentReferences {
    val paths = mutableSetOf<String>()

    fun add(value: String?) {
        if (value.isNullOrBlank()) return
        val raw = value.replace('\\', '/')
        remember(raw)
        if ('%' in raw) {
            val decoded = try {
                URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
            } catch (_: IllegalArgumentException) {
                return
            }
            remember(decoded)
        }
    }

    private fun remember(value: String) {
        val path = value.substringBefore('?').substringBefore('#')
        val folder = path.substringBeforeLast('/', "").substringAfterLast('/')
        if (folder in attachmentFolders) paths += "$folder/" + path.substringAfterLast('/')
        if ('/' !in path && path.isNotBlank() && path.length < 256 && '.' in path) {
            attachmentFolders.forEach { paths += "$it/$path" }
        }
    }

    fun json(value: String, ownedOnly: Boolean = false) {
        // Read every branch and nested annotation. Never materialize the conversation tree.
        fun visit(element: JsonElement, key: String?) {
            when (element) {
                is JsonArray -> element.forEach { visit(it, key) }
                is JsonObject -> element.forEach { (field, child) -> visit(child, field) }
                is JsonPrimitive -> if (element.isString &&
                    (!ownedOnly || key == "url" || key == "uri" || key == "audioUri")
                ) add(element.content)
            }
        }
        visit(Json.parseToJsonElement(value), null)
    }

    fun assistant(assistant: Assistant, ownedOnly: Boolean = false) {
        add((assistant.avatar as? Avatar.Image)?.url)
        add(assistant.background)
        add(assistant.voiceCallBackground)
        if (assistant.presetMessages.isNotEmpty()) json(JsonInstant.encodeToString(assistant.presetMessages), ownedOnly)
    }
}

internal fun eligibleAttachment(
    path: String,
    modified: Long,
    created: Long?,
    now: Long,
    retained: Set<String>,
    candidates: Set<String>?,
    removingAssistant: Boolean = false,
): Boolean {
    // Delivered captures use unique filenames. Only explicit ownership allows immediate removal.
    if (removingAssistant && candidates != null && path.startsWith("$SENTINEL_CAPTURE_DIRECTORY/")) {
        return path in candidates && path !in retained
    }
    val cutoff = now - FILE_GRACE_MS
    return modified > 0 && modified <= cutoff && (created == null || created <= cutoff) &&
        path !in retained && (candidates == null || path in candidates)
}

internal class StorageFileCleanup(context: Context, private val db: AppDatabase) {
    private val roots = mapOf(
        FileFolders.UPLOAD to context.filesDir,
        FileFolders.IMAGES to context.filesDir,
        SENTINEL_CAPTURE_DIRECTORY to context.filesDir,
        REFERENCES to context.noBackupFilesDir,
    )

    private fun rows(sql: String, consume: (Cursor) -> Unit) {
        db.openHelper.readableDatabase.query(sql).use { cursor ->
            while (cursor.moveToNext()) consume(cursor)
        }
    }

    private fun collectScoped(
        refs: AttachmentReferences,
        conversationIds: Set<String>,
        scopeIds: Set<String>,
        owned: Boolean,
    ) {
        rows("SELECT conversation_id, messages FROM message_node") { row ->
            if ((row.getString(0) in conversationIds) == owned) refs.json(row.getString(1), owned)
        }
        rows("SELECT assistant_id, images FROM moments") { row ->
            if ((row.getString(0) in scopeIds) == owned) refs.json(row.getString(1))
        }
        rows("SELECT assistant_id, cover_uri FROM moment_profiles") { row ->
            if ((row.getString(0) in scopeIds) == owned) refs.add(row.getString(1))
        }
    }

    fun ownedFiles(
        assistant: Assistant,
        conversationIds: Set<String>,
        scopeIds: Set<String>,
        settings: Settings,
    ): Set<String> {
        val refs = AttachmentReferences()
        refs.assistant(assistant, ownedOnly = true)
        settings.imageReferenceConfig.assistantRefs.filter { it.assistantId == assistant.id.toString() }
            .forEach { refs.add(it.imagePath) }
        collectScoped(refs, conversationIds, scopeIds, owned = true)
        return refs.paths
    }

    // Node favorites reference their source until the conversation is removed.
    // Run inside the same write transaction so a rollback restores both records.
    suspend fun preserveFavorites(conversationIds: Set<String>) {
        for (conversationId in conversationIds) {
            val dao = db.favoriteDao()
            val ids = dao.getFavoriteNodeIdsOfConversation(conversationId)
            ids.chunked(32).forEach { batch ->
                db.messageNodeDao().getNodesByIds(conversationId, batch).forEach nodeLoop@{ node ->
                    val key = NodeFavoriteAdapter.buildRefKey(conversationId, node.id)
                    val entity = dao.getByRefKey(key) ?: return@nodeLoop
                    if (entity.snapshotJson.isBlank()) {
                        dao.upsert(entity.copy(snapshotJson = NodeFavoriteAdapter.archive(node)))
                    }
                }
            }
        }
    }

    private fun protectedPaths(
        settings: Settings,
        excludedConversationIds: Set<String>,
        excludedScopeIds: Set<String>,
    ): Set<String> {
        check(!settings.init)
        val refs = AttachmentReferences()
        refs.add((settings.displaySetting.userAvatar as? Avatar.Image)?.url)
        settings.assistants.forEach { refs.assistant(it) }
        refs.add(settings.imageReferenceConfig.userImagePath)
        settings.imageReferenceConfig.assistantRefs.forEach { refs.add(it.imagePath) }
        collectScoped(refs, excludedConversationIds, excludedScopeIds, owned = false)
        if (excludedConversationIds.isNotEmpty()) {
            rows(
                """SELECT n.conversation_id, n.messages FROM message_node n
                    JOIN favorites f ON f.ref_key = 'node:' || n.conversation_id || ':' || n.id
                    WHERE f.snapshot_json = ''"""
            ) { row ->
                if (row.getString(0) in excludedConversationIds) refs.json(row.getString(1))
            }
        }
        rows("SELECT snapshot_json, ref_json, meta_json FROM favorites") { row ->
            for (index in 0..2) row.getString(index)?.takeIf { it.isNotBlank() }?.let { refs.json(it) }
        }
        rows("SELECT path, source_paths FROM GenMediaEntity") { row ->
            refs.add(row.getString(0))
            row.getString(1)?.takeIf { it.isNotBlank() }?.let { paths ->
                if (paths.trimStart().startsWith("[")) refs.json(paths) else refs.add(paths)
            }
        }
        return refs.paths
    }

    suspend fun scan(
        settings: Settings,
        excludedConversationIds: Set<String>,
        excludedScopeIds: Set<String>,
    ): StorageFileResult = process(
        protectedPaths(settings, excludedConversationIds, excludedScopeIds), null, manual = false,
    )

    // Take the writer lock before rebuilding references. A new favorite must not slip
    // between the final database read and unlinking its attachment.
    suspend fun clean(
        settings: Settings,
        candidates: Set<String>,
        manual: Boolean = false,
    ): StorageFileResult = db.withTransaction {
        process(protectedPaths(settings, emptySet(), emptySet()), candidates, manual)
    }

    private suspend fun process(
        retained: Set<String>,
        candidates: Set<String>?,
        manual: Boolean,
    ): StorageFileResult {
        val now = System.currentTimeMillis()
        val managed = mutableMapOf<String, Long>()
        rows("SELECT relative_path, created_at FROM managed_files WHERE folder IN ('upload', 'images')") {
            managed[it.getString(0)] = it.getLong(1)
        }
        val paths = mutableSetOf<String>()
        var bytes = 0L
        for ((folder, root) in roots) {
            val directory = root.canonicalFile.resolve(folder)
            if (directory.canonicalFile != directory) continue
            val entries = if (directory.exists()) checkNotNull(directory.listFiles()) else emptyArray()
            for (file in entries) {
                val path = "$folder/" + file.name
                val created = managed.remove(path)
                if (!file.isFile || file.canonicalFile != file) continue
                if (!eligibleAttachment(path, file.lastModified(), created, now, retained, candidates,
                        removingAssistant = !manual && candidates != null)) continue
                val size = file.length()
                if (candidates != null) {
                    if (!file.delete()) continue
                    if (created != null) db.managedFileDao().deleteByPath(path)
                }
                paths += path
                bytes += size
            }
            if (manual && folder != REFERENCES) {
                managed.forEach { (path, created) ->
                    if (path.startsWith("$folder/") && '/' !in path.substringAfter('/') &&
                        path !in retained && created <= now - FILE_GRACE_MS &&
                        !directory.resolve(path.substringAfter('/')).exists()
                    ) db.managedFileDao().deleteByPath(path)
                }
            }
        }
        return StorageFileResult(paths, bytes)
    }
}
