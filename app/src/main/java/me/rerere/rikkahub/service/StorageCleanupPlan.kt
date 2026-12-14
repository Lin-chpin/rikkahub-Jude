package me.rerere.rikkahub.service

import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.datastore.Settings
import kotlin.uuid.Uuid

class StorageBusyException : IllegalStateException()

class StorageCleanupReport internal constructor(
    internal val plan: StorageCleanupPlan,
    internal val paths: Set<String>,
    val files: Int,
    val fileBytes: Long,
    val databaseBytes: Long,
    val freedBytes: Long = 0,
) {
    val conversations = plan.owners.size
    val nodes = plan.nodes
    val moments = plan.moments
    val questions = plan.questions
    val memories = plan.memories
    val lorebooks = plan.books.size
}

internal data class StorageCleanupPlan(
    val owners: Map<String, String>,
    val scopes: Set<String>,
    val memoryKeys: Set<String>,
    val books: Set<Uuid>,
    val references: Set<Pair<String, String>>,
    val nodes: Int,
    val moments: Int,
    val questions: Int,
    val memories: Int,
)

internal fun SupportSQLiteDatabase.conversationOwners(): Map<String, String> =
    query("SELECT id, assistant_id FROM conversationentity").use { rows ->
        buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getString(1)) }
    }

internal fun SupportSQLiteDatabase.cleanupPlan(settings: Settings, target: String? = null): StorageCleanupPlan {
    val counts = mutableMapOf<String, MutableMap<String, Int>>()
    query("""
        SELECT 'moment', assistant_id, count(*) FROM moments GROUP BY assistant_id
        UNION ALL SELECT 'question', scope_id, count(*) FROM anonymous_questions GROUP BY scope_id
        UNION ALL SELECT 'profile', assistant_id, 0 FROM moment_profiles
        UNION ALL SELECT 'profile', scope_id, 0 FROM anonymous_question_profiles
        UNION ALL SELECT 'memory', assistant_id, count(*) FROM memoryentity GROUP BY assistant_id
        UNION ALL SELECT 'node', conversation_id, count(*) FROM message_node GROUP BY conversation_id
    """.trimIndent()).use { rows ->
        while (rows.moveToNext()) {
            counts.getOrPut(rows.getString(0)) { mutableMapOf() }[rows.getString(1)] = rows.getInt(2)
        }
    }
    return planStorageCleanup(settings, conversationOwners(), counts, target)
}

internal fun planStorageCleanup(
    settings: Settings,
    owners: Map<String, String>,
    counts: Map<String, Map<String, Int>>,
    target: String? = null,
): StorageCleanupPlan {
    check(!settings.init && settings.assistants.isNotEmpty())
    val live = settings.assistants.mapTo(mutableSetOf()) { it.id.toString() }
    val retained = owners.filterValues { it in live }.keys
    val removed = owners.filterValues { it !in live && (target == null || it == target) }
    // A temporarily disabled persona may become independent again. Preserve its history.
    fun stale(id: String) = Uuid.parseOrNull(id) != null && id !in live && id !in retained &&
        (target == null || id == target || id in removed)
    val scopes = listOf("moment", "question", "profile").flatMap { counts[it].orEmpty().keys }
        .filterTo(mutableSetOf(), ::stale)
    val keys = counts["memory"].orEmpty().keys.filterTo(mutableSetOf()) {
        stale(it.removePrefix("conversation:"))
    }
    val books = settings.lorebooks.filter { book ->
        val key = book.emergentMemoryOwnerKey ?: return@filter false
        when {
            key.startsWith("assistant:") -> stale(key.removePrefix("assistant:"))
            key.startsWith("conversation:") -> stale(key.removePrefix("conversation:"))
            else -> false
        }
    }.mapTo(mutableSetOf()) { it.id }
    val references = settings.imageReferenceConfig.assistantRefs
        .filter { stale(it.assistantId) }
        .mapTo(mutableSetOf()) { it.assistantId to it.imagePath }
    fun total(type: String, ids: Set<String>) = ids.sumOf { counts[type]?.get(it) ?: 0 }
    return StorageCleanupPlan(
        removed, scopes, keys, books, references, total("node", removed.keys),
        total("moment", scopes), total("question", scopes), total("memory", keys),
    )
}

internal fun StorageCleanupPlan.projectSettings(settings: Settings): Settings {
    val config = settings.imageReferenceConfig
    return settings.copy(
        lorebooks = settings.lorebooks.filterNot { it.id in books },
        imageReferenceConfig = config.copy(
            assistantRefs = config.assistantRefs.filterNot { (it.assistantId to it.imagePath) in references },
        ),
    )
}
