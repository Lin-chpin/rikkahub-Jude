package me.rerere.rikkahub.service

import android.app.Application
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.ConversationOwner
import kotlin.uuid.Uuid

class UnreadConversationTracker internal constructor(
    saved: Set<String>,
    private val ownerExists: (Uuid) -> Boolean = { true },
    private val save: (Set<String>) -> Unit,
) {
    // Local marks can outlive the database replaced by a backup. Keep them hidden until checked.
    private val pending = buildMap {
        for (entry in saved) {
            val id = Uuid.parseOrNull(entry.substringBefore(':')) ?: continue
            val owner = Uuid.parseOrNull(entry.substringAfter(':', "")) ?: continue
            put(id, owner)
        }
    }.toMutableMap()
    private val owners = mutableMapOf<Uuid, Uuid>()
    private val conversations = MutableStateFlow(emptySet<Uuid>())
    private val assistants = MutableStateFlow(emptySet<Uuid>())
    val unreadConversationIds = conversations.asStateFlow()
    val unreadAssistantIds = assistants.asStateFlow()

    // Only the resumed chat page owns visibility. Process foreground alone includes settings and overlays.
    private var activeConversationId: Uuid? = null

    internal suspend fun restoreUnread(loadOwners: suspend (List<String>) -> List<ConversationOwner>) {
        val ids = synchronized(this) { pending.keys.map { it.toString() } }
        if (ids.isEmpty()) return
        // Stay below SQLite's bind limit even after a long absence.
        val restored = ids.chunked(900).flatMap { loadOwners(it) }
        synchronized(this) {
            // Reads, moves and new replies during the query take precedence over its snapshot.
            var changed = false
            for (row in restored) {
                val id = Uuid.parseOrNull(row.id) ?: continue
                val owner = Uuid.parseOrNull(row.assistantId) ?: continue
                if (!ownerExists(owner)) continue
                val previous = pending.remove(id) ?: continue
                if (previous != owner) changed = true
                owners[id] = owner
            }
            if (pending.isNotEmpty()) changed = true
            pending.clear()
            publish(persist = changed)
        }
    }

    @Synchronized
    fun isConversationVisible(id: Uuid): Boolean = activeConversationId == id

    @Synchronized
    fun onConversationVisible(id: Uuid) {
        activeConversationId = id
        clear(id)
    }

    @Synchronized
    fun onConversationHidden(id: Uuid) {
        if (activeConversationId == id) activeConversationId = null
    }

    @Synchronized
    internal fun markUnread(conversationId: Uuid, assistantId: Uuid) {
        if (activeConversationId == conversationId || !ownerExists(assistantId)) return
        pending.remove(conversationId)
        if (owners.put(conversationId, assistantId) != assistantId) publish()
    }

    @Synchronized
    internal fun clear(id: Uuid) {
        if (pending.remove(id) != null || owners.remove(id) != null) publish()
    }

    @Synchronized
    internal fun move(id: Uuid, assistantId: Uuid) {
        if (id !in owners && id !in pending) return
        if (!ownerExists(assistantId)) clear(id) else markUnread(id, assistantId)
    }

    @Synchronized
    internal fun retainAssistants(ids: Set<Uuid>) {
        if (owners.values.retainAll(ids)) publish()
    }

    private fun publish(persist: Boolean = true) {
        if (persist) {
            val marks = owners.mapTo(mutableSetOf()) { (id, owner) -> "$id:$owner" }
            pending.mapTo(marks) { (id, owner) -> "$id:$owner" }
            save(marks)
        }
        conversations.value = owners.keys.toSet()
        assistants.value = owners.values.toSet()
    }

    companion object {
        internal fun create(
            context: Application,
            settings: SettingsStore,
            scope: AppScope,
            conversations: ConversationDAO,
        ): UnreadConversationTracker {
            val prefs = context.getSharedPreferences("unread_conversations", Context.MODE_PRIVATE)
            val tracker = UnreadConversationTracker(
                saved = prefs.getStringSet("owners", emptySet()).orEmpty(),
                ownerExists = { id -> settings.settingsFlow.value.let { it.init || it.getAssistantById(id) != null } },
                save = { prefs.edit().putStringSet("owners", it).apply() },
            )
            scope.launch(Dispatchers.IO) {
                settings.settingsFlow.first { !it.init }
                tracker.restoreUnread(conversations::nonEmptyConversationOwners)
            }
            scope.launch {
                // The placeholder settings emitted at startup must never clear restored marks.
                settings.settingsFlow.filterNot { it.init }
                    .map { settings -> settings.assistants.mapTo(mutableSetOf()) { it.id } }
                    .distinctUntilChanged()
                    .collect { tracker.retainAssistants(it) }
            }
            return tracker
        }
    }
}

internal fun UIMessage.isNewChatReply(previousId: Uuid?, previousParts: List<UIMessagePart>?): Boolean {
    if (role != MessageRole.ASSISTANT) return false
    val visible = parts.filterNot { it is UIMessagePart.Reasoning }
    return !visible.isEmptyUIMessage() &&
        (id != previousId || visible != previousParts?.filterNot { it is UIMessagePart.Reasoning })
}
