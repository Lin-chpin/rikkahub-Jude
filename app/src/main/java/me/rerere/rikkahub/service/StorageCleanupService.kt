package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.RecycleBinKind
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.repository.AnonymousQuestionRepository
import me.rerere.rikkahub.data.repository.MomentRepository
import me.rerere.rikkahub.ui.pages.assistant.withAssistantRemoved
import java.io.File
import kotlin.uuid.Uuid

class StorageCleanupService(
    context: Context,
    private val appScope: AppScope,
    private val store: SettingsStore,
    private val database: AppDatabase,
    private val chat: ChatService,
    private val moments: MomentRepository,
    private val questions: AnonymousQuestionRepository,
    private val fts: MessageFtsManager,
) {
    private val lock = Mutex()
    private val files = StorageFileCleanup(context, database)
    private val db get() = database.openHelper.writableDatabase

    fun removeAssistant(id: Uuid) {
        appScope.launch(Dispatchers.IO) {
            try {
                lock.withLock {
                    val target = id.toString()
                    val ids = db.conversationOwners().filterValues { it == target }.keys
                    var previous: Settings? = null
                    withContext(NonCancellable) {
                        store.update { current ->
                            current.withAssistantRemoved(id, ids)?.also { previous = current } ?: current
                        }
                    }
                    val before = previous ?: return@withLock
                    val assistant = before.assistants.single { it.id == id }
                    val settings = store.cleanupSnapshot()
                    if (settings.assistants.any { it.id == id }) return@withLock
                    val plan = db.cleanupPlan(settings, target)
                    val candidates = files.ownedFiles(assistant, plan.owners.keys, plan.scopes, before)
                    deleteRecords(plan, settings)
                    val trashCandidates = removeAssistantTrash(target)
                    store.withCleanupSnapshot { files.clean(it, candidates + trashCandidates) }
                    fts.flushForCleanup()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                // Any remaining orphaned records are discoverable by the manual scan.
                Log.e("StorageCleanup", "Assistant cleanup incomplete: ${error.javaClass.simpleName}")
            }
        }
    }

    internal suspend fun discardRecycleBinEntry(id: String): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            store.withCurrentSettings { settings ->
                val candidates = database.withTransaction {
                    val dao = database.recycleBinDao()
                    val entry = dao.getById(id) ?: return@withTransaction null
                    val refs = AttachmentReferences().apply { trashed(entry) }
                    if (entry.kind == RecycleBinKind.CONVERSATION) {
                        entry.conversationId?.let { conversationId ->
                            dao.getFavoritesForConversation(conversationId).forEach { favoriteId ->
                                dao.getById(favoriteId)?.let(refs::trashed)
                                dao.deleteById(favoriteId)
                            }
                        }
                    }
                    dao.deleteById(id)
                    refs.paths
                } ?: return@withCurrentSettings false
                try {
                    files.clean(settings, candidates, manual = true)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // The trash row is already gone. The next storage cleanup can retry leftover files.
                    Log.w("StorageCleanup", "Recycle bin attachment cleanup incomplete: ${error.javaClass.simpleName}")
                }
                true
            }
        }
    }

    private suspend fun removeAssistantTrash(assistantId: String): Set<String> = database.withTransaction {
        val dao = database.recycleBinDao()
        val refs = AttachmentReferences()
        dao.getForAssistant(assistantId).forEach { id -> dao.getById(id)?.let(refs::trashed) }
        dao.deleteForAssistant(assistantId)
        refs.paths
    }

    suspend fun scan(): StorageCleanupReport = withContext(Dispatchers.IO) {
        lock.withLock {
            val settings = store.cleanupSnapshot()
            val plan = db.cleanupPlan(settings)
            val result = files.scan(plan.projectSettings(settings), plan.owners.keys, plan.scopes)
            StorageCleanupReport(plan, result.paths, result.files, result.fileBytes, databaseBytes())
        }
    }

    suspend fun clean(report: StorageCleanupReport): StorageCleanupReport = withContext(Dispatchers.IO) {
        lock.withLock {
            chat.whileChatIdle {
                val settings = store.cleanupSnapshot()
                val plan = db.cleanupPlan(settings)
                check(plan == report.plan) { "Cleanup candidates changed" }
                val before = databaseBytes()
                val actual = deleteRecords(plan, settings)
                val removed = store.withCleanupSnapshot { files.clean(it, report.paths, manual = true) }
                fts.flushForCleanup()
                checkpoint()
                db.execSQL("VACUUM")
                checkpoint()
                val after = databaseBytes()
                StorageCleanupReport(actual, emptySet(), removed.files, removed.fileBytes, after,
                    (removed.fileBytes + before - after).coerceAtLeast(0))
            }
        }
    }

    private suspend fun deleteRecords(plan: StorageCleanupPlan, settings: Settings): StorageCleanupPlan {
        val live = settings.assistants.map { it.id }.toSet()
        if (plan.books.isNotEmpty() || plan.references.isNotEmpty()) {
            store.update { current ->
                check(current.assistants.map { it.id }.toSet() == live)
                check(current.lorebooks == settings.lorebooks)
                check(current.imageReferenceConfig == settings.imageReferenceConfig)
                plan.projectSettings(current)
            }
        }
        var nodes = 0
        for ((id, owner) in plan.owners) {
            check(store.cleanupSnapshot().assistants.none { it.id.toString() == owner })
            nodes += chat.deleteOwnedConversation(Uuid.parse(id), owner)
        }
        val latest = store.cleanupSnapshot()
        check(latest.assistants.map { it.id }.toSet() == live)
        return database.withTransaction {
            val remaining = db.conversationOwners().keys
            check(plan.scopes.none { it in remaining })
            check(plan.memoryKeys.none { it.removePrefix("conversation:") in remaining })
            plan.copy(
                nodes = nodes,
                moments = plan.scopes.sumOf { moments.deleteScope(it) },
                questions = plan.scopes.sumOf { questions.deleteScope(it) },
                memories = plan.memoryKeys.sumOf { key ->
                    val dao = database.memoryDao()
                    val count = dao.getMemoriesOfAssistant(key).size
                    dao.deleteMemoriesOfAssistant(key)
                    count
                },
            )
        }
    }

    private fun checkpoint() {
        db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
            check(cursor.moveToFirst() && cursor.getInt(0) == 0) { "Database is busy" }
        }
    }

    private fun databaseBytes(): Long {
        val path = checkNotNull(db.path)
        return File(path).length() + File("$path-wal").length()
    }
}
