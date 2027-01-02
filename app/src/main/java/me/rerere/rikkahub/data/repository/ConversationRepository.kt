package me.rerere.rikkahub.data.repository

import android.net.Uri
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.fts.MessageFtsChanges
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.RecycleBinEntity
import me.rerere.rikkahub.data.db.entity.RecycleBinEntry
import me.rerere.rikkahub.data.db.entity.RecycleBinKind
import me.rerere.rikkahub.data.db.entity.TrashedConversation
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.mcp.mcpTaskRecord
import me.rerere.rikkahub.data.mcp.mcpTaskReplySource
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.gapsFromStoredIndices
import me.rerere.rikkahub.data.model.CompressionTimeMode
import me.rerere.rikkahub.data.model.CompressionUndoSnapshot
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import java.time.Instant
import kotlin.uuid.Uuid

class ConversationRepository(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
) {
    private var replacementToken: Any = Any()

    companion object {
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
        private const val NODE_DELETE_BATCH_SIZE = 900
    }

    internal fun observeConversationOwner(id: Uuid): Flow<Uuid?> =
        conversationDAO.observeOwner(id.toString()).map { it?.let(Uuid::parseOrNull) }

    internal suspend fun conversationOwner(id: Uuid): Uuid? =
        conversationDAO.ownerOf(id.toString())?.let { Uuid.parseOrNull(it) }

    internal suspend fun latestUpdatedConversationId(owners: Set<Uuid>): Uuid? =
        if (owners.isEmpty()) null else conversationDAO.latestUpdatedId(owners.map { it.toString() })
            ?.let { Uuid.parseOrNull(it) }

    internal suspend fun getRecentConversationSummaries(assistantId: Uuid, limit: Int): List<Conversation> =
        conversationDAO.recentSummaries(assistantId.toString(), limit).map(::conversationSummaryToConversation)

    internal suspend fun getMostRecentConversationId(assistantId: Uuid): Uuid? =
        conversationDAO.mostRecentId(assistantId.toString())?.let { Uuid.parse(it) }

    internal suspend fun getInferenceConversation(id: Uuid): Conversation? =
        getPersistedConversationVisibleOnly(id)?.first

    internal suspend fun getLastConversationMessage(
        id: Uuid,
        predicate: (UIMessage) -> Boolean = { true },
    ): UIMessage? = database.withTransaction { messageNodeDAO.lastChatMessage(id.toString(), predicate) }

    internal suspend fun hasTaskRecord(id: Uuid, taskId: String): Boolean =
        messageNodeDAO.taskNode(id.toString(), taskId) != null

    internal suspend fun pollingState(id: Uuid, taskId: String): PollingState? = database.withTransaction {
        val owner = conversationOwner(id) ?: return@withTransaction null
        messageNodeDAO.readPollingState(id.toString(), owner, taskId)
    }

    fun getConversationsOfAssistant(assistantId: Uuid): Flow<List<Conversation>> {
        return conversationDAO
            .getConversationsOfAssistant(assistantId.toString())
            .map { flow ->
                flow.map { entity ->
                    // 列表视图不需要完整的 nodes，使用空列表
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun getConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    internal suspend fun getMemoryOwnerConversation(uuid: Uuid): Conversation? =
        conversationDAO.getConversationById(uuid.toString())?.let { conversationEntityToConversation(it, emptyList()) }

    internal suspend fun getConversationIdsUsingLorebook(bookId: Uuid): Set<String> =
        conversationDAO.getConversationIdsUsingLorebook(JsonInstant.encodeToString(bookId)).toSet()

    suspend fun getConversationById(uuid: Uuid): Conversation? {
        val entity = conversationDAO.getConversationById(uuid.toString())
        return if (entity != null) {
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes.nodes)
        } else null
    }

    internal suspend fun getPersistedConversation(uuid: Uuid, stats: HistoryReadStats? = null): Pair<Conversation, PersistedConversationNodes?>? =
        database.withTransaction {
            val entity = stats.query { conversationDAO.getConversationById(uuid.toString()) } ?: return@withTransaction null
            val stored = loadMessageNodes(entity.id, stats)
            val conversation = conversationEntityToConversation(entity, stored.nodes)
            val baseline = persistedNodes(conversation, stored.indices).takeIf {
                conversation.messageNodes.size == stored.nodes.size &&
                    stored.indices?.let { indices ->
                        indices.indices.all { i -> indices[i] >= 0 && (i == 0 || indices[i] > indices[i - 1]) }
                    } != false
            }
            conversation to baseline
        }

    internal suspend fun getPersistedConversationVisibleOnly(
        uuid: Uuid,
        lazyThreshold: Int = 0,
        stats: HistoryReadStats? = null,
    ): Pair<Conversation, PersistedConversationNodes?>? = database.withTransaction {
        val entity = stats.query { conversationDAO.getConversationById(uuid.toString()) } ?: return@withTransaction null
        val compressedIds = runCatching {
            JsonInstant.decodeFromString<Set<Uuid>>(entity.compressedMessageNodeIds)
        }.getOrDefault(emptySet())
        if (compressedIds.size <= lazyThreshold) {
            return@withTransaction getPersistedConversation(uuid, stats)
        }
        val meta = stats.query { messageNodeDAO.getNodeMetaOfConversation(entity.id) }
        val history = visibleHistory(meta, compressedIds) ?: return@withTransaction getPersistedConversation(uuid, stats)
        val visibleMeta = history.rows
        val unloadedCount = meta.size - visibleMeta.size
        val visibleNodes = loadSelectedNodes(entity.id, visibleMeta.map { it.id }, stats)
        if (visibleNodes.size != visibleMeta.size) return@withTransaction getPersistedConversation(uuid, stats)
        val conversation = conversationEntityToConversation(
            entity,
            visibleNodes,
            hasUnloadedCompressedNodes = true,
            unloadedCompressedNodeCount = unloadedCount,
        )
        if (conversation.messageNodes.size != visibleMeta.size) return@withTransaction getPersistedConversation(uuid, stats)
        val indices = visibleMeta.map { it.nodeIndex }
        val missingTail = hiddenLastTurn(visibleNodes, history.positions, meta.size) {
            messageNodeDAO.lastChatMessage(entity.id) { true }
        }
        conversation.copy(
            unloadedGapsBefore = conversation.messageNodes.gapsFromStoredIndices(history.positions),
            unloadedReplyPositions = history.archivedReplies,
            storedNodeOrder = meta.map { Uuid.parse(it.id) },
            unloadedTailPosition = visibleNodes.size,
            unloadedLastTurn = missingTail,
        ) to PersistedConversationNodes(
            conversation.messageNodes, replacementToken, indices,
            nextIndex = meta.last().nodeIndex + 1, metadata = conversation,
        )
    }

    internal suspend fun searchHistoryNodeIds(id: Uuid, keyword: String): List<Uuid>? =
        messageFtsManager.historyNodeIds(id.toString(), keyword)?.mapNotNull { Uuid.parseOrNull(it) }

    // Returned pages are detached from the live session and its persistence baseline.
    internal suspend fun getHistoryNodes(id: Uuid, nodeIds: List<Uuid>): List<MessageNode> =
        if (nodeIds.isEmpty()) emptyList() else database.withTransaction {
            loadSelectedNodes(id.toString(), nodeIds.distinct().map { it.toString() })
        }

    private suspend fun loadSelectedNodes(id: String, ids: List<String>, stats: HistoryReadStats? = null): List<MessageNode> {
        val favorites = stats.query { favoriteDAO.getFavoriteNodeIdsOfConversation(id).toHashSet() }
        val nodes = ArrayList<MessageNode>(ids.size)
        for (batch in ids.chunked(128)) {
            val rows = stats.query { messageNodeDAO.getNodesByIds(id, batch) }.associateBy { it.id }
            for (key in batch) {
                val row = rows[key] ?: continue
                nodes.add(MessageNode(
                    id = Uuid.parse(row.id),
                    messages = stats.decodeMessages(row.messages),
                    selectIndex = row.selectIndex,
                    isFavorite = key in favorites,
                ))
            }
        }
        return nodes
    }

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    internal suspend fun insertConversation(conversation: Conversation): PersistedConversationNodes =
        database.withTransaction {
            check(!conversation.hasUnloadedCompressedNodes)
            conversationDAO.insert(
                conversationToConversationEntity(conversation)
            )
            saveMessageNodes(conversation.id.toString(), conversation.messageNodes)
            messageFtsManager.enqueueConversation(conversation.id.toString())
            persistedNodes(conversation)
        }

    internal suspend fun commitTransfer(prepare: suspend () -> List<Conversation>) {
        database.withTransaction { replaceAllConversations(prepare()) }
    }

    suspend fun replaceAllConversations(conversations: List<Conversation>) {
        database.withTransaction {
            conversationDAO.deleteAll()
            conversations.forEach { conversation ->
                conversationDAO.insert(conversationToConversationEntity(conversation))
                saveMessageNodes(conversation.id.toString(), conversation.messageNodes)
            }
            messageFtsManager.enqueueAll()
            // A session that predates a bulk import cannot reuse its old node snapshot.
            replacementToken = Any()
        }
    }

    internal suspend fun updateConversation(
        conversation: Conversation,
        baseline: PersistedConversationNodes?,
    ): PersistedConversationNodes = database.withTransaction {
        updateConversationInTransaction(conversation, baseline)
    }

    internal suspend fun updateAlbumConversation(
        conversation: Conversation,
        baseline: PersistedConversationNodes?,
        image: AssistantAlbumImage,
    ): PersistedConversationNodes? = database.withTransaction {
        val conversationId = image.conversationId.toString()
        val stored = conversationDAO.getConversationById(conversationId) ?: return@withTransaction null
        if (stored.assistantId != image.assistantId.toString()) return@withTransaction null
        if (baseline != null && baseline.replacementToken !== replacementToken) return@withTransaction null
        val node = messageNodeDAO.getNodesByIds(conversationId, listOf(image.nodeId.toString())).singleOrNull()
            ?: return@withTransaction null
        val message = decodeAlbumMessages(node.messages).getOrNull(image.variantIndex)
        if (message?.matchesAlbumImage(image) != true) return@withTransaction null

        updateConversationInTransaction(conversation, baseline)
    }

    internal suspend fun deleteAlbumFileIfUnreferenced(imageUrl: String, delete: suspend () -> Unit) {
        val uri = Uri.parse(imageUrl)
        if (uri.scheme != "file" && !imageUrl.startsWith('/')) return
        val name = uri.lastPathSegment?.takeIf(String::isNotBlank) ?: return
        val encodedName = uri.encodedPath?.substringAfterLast('/')?.takeIf(String::isNotBlank) ?: name
        // Match the file name conservatively so alternate encodings or saved snapshots retain the file.
        database.withTransaction {
            if (!messageNodeDAO.hasAttachmentReference(encodedName, name)) delete()
        }
    }

    internal suspend fun deleteUnreferencedChatFiles(uris: List<Uri>) {
        database.withTransaction {
            val unreferenced = uris.distinct().filter { uri ->
                if (uri.scheme != "file") return@filter false
                val name = uri.lastPathSegment ?: return@filter false
                val encoded = uri.encodedPath?.substringAfterLast('/') ?: name
                !messageNodeDAO.hasAttachmentReference(encoded, name)
            }
            filesManager.deleteChatFiles(unreferenced)
        }
    }

    internal suspend fun deleteStickerCacheIfUnused(url: String, delete: () -> Unit) {
        database.withTransaction {
            // Keep cached images available to historical messages and saved copies of them.
            if (!messageNodeDAO.hasAttachmentReference(JsonInstant.encodeToString(url), url)) delete()
        }
    }

    private suspend fun updateConversationInTransaction(
        conversation: Conversation,
        baseline: PersistedConversationNodes?,
    ): PersistedConversationNodes {
        val conversationId = conversation.id.toString()
        check(!conversation.hasUnloadedCompressedNodes)
        val known = baseline?.takeIf { it.visibleIndices == null && it.replacementToken === replacementToken }
        val slots = known?.fullIndices
        val plan = if (known != null) {
            createMessageNodeSyncPlan(known.nodes, conversation.messageNodes) { index, node ->
                messageNodeToEntity(conversationId, slots?.slot(index) ?: index, node)
            }
        } else {
            createMessageNodeSyncPlan(
                currentNodes = messageNodeDAO.getNodesOfConversation(conversationId),
                updatedNodes = messageNodesToEntities(conversationId, conversation.messageNodes),
            )
        }

        writeMetadata(conversation, known)
        plan.deletes.chunked(NODE_DELETE_BATCH_SIZE).forEach { messageNodeDAO.deleteByIds(it) }
        if (plan.updates.isNotEmpty()) {
            messageNodeDAO.updateAll(plan.updates)
        }
        if (plan.inserts.isNotEmpty()) {
            messageNodeDAO.insertNewAll(plan.inserts)
        }
        val insertedIds = plan.inserts.mapTo(mutableSetOf(), MessageNodeEntity::id)
        messageFtsManager.enqueueUpdate(
            conversationId,
            MessageFtsChanges(added = insertedIds, touched = plan.ftsNodeIds - insertedIds),
        )
        return persistedNodes(conversation, slots?.let { List(conversation.messageNodes.size, it::slot) })
    }

    private suspend fun writeMetadata(conversation: Conversation, baseline: PersistedConversationNodes?) {
        val previous = baseline?.metadata
        if (previous != null && conversation.sameStoredMetadata(previous)) {
            if (previous.updateAt != conversation.updateAt || previous.chatSuggestions != conversation.chatSuggestions) {
                check(conversationDAO.updateActivity(
                    conversation.id.toString(), conversation.updateAt.toEpochMilli(),
                    JsonInstant.encodeToString(conversation.chatSuggestions),
                ) == 1)
            }
        } else if (previous != null && conversation.sameCompressionMetadata(previous)) {
            check(conversationDAO.updateDetails(
                conversation.id.toString(), conversation.title, conversation.assistantId.toString(), conversation.isPinned,
                conversation.createAt.toEpochMilli(), conversation.updateAt.toEpochMilli(),
                JsonInstant.encodeToString(conversation.chatSuggestions), conversation.customSystemPrompt.orEmpty(),
                JsonInstant.encodeToString(conversation.modeInjectionIds), JsonInstant.encodeToString(conversation.lorebookIds),
            ) == 1)
        } else {
            conversationDAO.update(conversationMetadataEntity(conversation))
        }
    }

    internal suspend fun saveMetadata(
        conversation: Conversation,
        baseline: PersistedConversationNodes,
    ): PersistedConversationNodes = database.withTransaction {
        check(baseline.replacementToken === replacementToken && conversationDAO.existsById(conversation.id.toString()))
        writeMetadata(conversation, baseline)
        baseline.copy(metadata = conversation.copy(messageNodes = baseline.nodes))
    }

    // Only the validated single-row target can be deleted. Hidden rows never enter a deletion diff.
    internal suspend fun saveVisibleChanges(
        conversation: Conversation,
        baseline: PersistedConversationNodes,
        deletedId: Uuid? = null,
    ): PersistedConversationNodes = database.withTransaction {
        val id = conversation.id.toString()
        check(conversation.hasUnloadedCompressedNodes == (baseline.visibleIndices != null))
        check(baseline.replacementToken === replacementToken)
        check(conversationDAO.existsById(id))
        val next = baseline.afterVisibleChanges(conversation, deletedId)
        val before = baseline.nodes.associateBy { it.id }
        val indices = checkNotNull(next.visibleIndices ?: next.fullIndices)
        val updates = mutableListOf<MessageNodeEntity>()
        val inserts = mutableListOf<MessageNodeEntity>()
        next.nodes.forEachIndexed { index, node ->
            val previous = before[node.id]
            if (previous == null) inserts += messageNodeToEntity(id, indices[index], node)
            else if (previous !== node && previous != node) updates += messageNodeToEntity(id, indices[index], node)
        }
        writeMetadata(conversation, baseline)
        val removed = deletedId?.takeIf { it in before }?.toString()
        if (removed != null) messageNodeDAO.deleteById(removed)
        if (updates.isNotEmpty()) messageNodeDAO.updateAll(updates)
        if (inserts.isNotEmpty()) messageNodeDAO.insertNewAll(inserts)
        if (updates.isNotEmpty() || inserts.isNotEmpty() || removed != null) {
            messageFtsManager.enqueueUpdate(
                id, MessageFtsChanges(
                    added = inserts.mapTo(mutableSetOf(), MessageNodeEntity::id),
                    touched = updates.mapTo(mutableSetOf(), MessageNodeEntity::id) + listOfNotNull(removed),
                ),
            )
        }
        next
    }

    internal suspend fun appendMessageNode(
        conversation: Conversation,
        node: MessageNode,
        baseline: PersistedConversationNodes,
    ): PersistedConversationNodes = database.withTransaction {
        val indices = baseline.visibleIndices
        check(conversation.hasUnloadedCompressedNodes == (indices != null))
        if (baseline.replacementToken === replacementToken) {
            val conversationId = conversation.id.toString()
            val tail = baseline.nextIndex
            val entity = messageNodeToEntity(conversationId, tail, node)
            if (indices != null) {
                check(indices.size == conversation.messageNodes.lastIndex && conversationDAO.existsById(conversationId))
            }
            writeMetadata(conversation, baseline)
            messageNodeDAO.insertNewAll(listOf(entity))
            messageFtsManager.enqueueUpdate(conversationId, MessageFtsChanges(added = setOf(entity.id)))
            baseline.copy(
                nodes = conversation.messageNodes, visibleIndices = indices?.plus(tail),
                fullIndices = baseline.fullIndices?.plus(tail), nextIndex = tail + 1, metadata = conversation,
            )
        } else {
            check(indices == null)
            updateConversationInTransaction(conversation, baseline = null)
        }
    }

    private fun persistedNodes(conversation: Conversation, indices: List<Int>? = null) =
        PersistedConversationNodes(
            conversation.messageNodes, replacementToken, fullIndices = indices, metadata = conversation,
            nextIndex = indices?.lastOrNull()?.plus(1) ?: conversation.messageNodes.size,
        )

    fun recycleBinEntries() = database.recycleBinDao().listEntries()

    internal suspend fun recycleBinEntry(id: String): RecycleBinEntry? =
        database.recycleBinDao().getEntry(id)

    internal suspend fun countConversationFavorites(id: Uuid): Int =
        favoriteDAO.countForConversation(id.toString())

    internal suspend fun trashConversation(conversationId: Uuid, fallbackTitle: String): RecycleBinEntry? =
        database.withTransaction {
            val id = conversationId.toString()
            val entity = conversationDAO.getConversationById(id) ?: return@withTransaction null
            val stored = loadMessageNodes(id)
            val conversation = conversationEntityToConversation(entity, stored.nodes)
            val snapshot = TrashedConversation(conversation, favoriteDAO.getForConversation(id))
            val row = RecycleBinEntity(
                id = Uuid.random().toString(),
                kind = RecycleBinKind.CONVERSATION,
                title = conversation.title.ifBlank { fallbackTitle },
                deletedAt = System.currentTimeMillis(),
                conversationId = id,
                assistantId = entity.assistantId,
                snapshotJson = JsonInstant.encodeToString(snapshot),
            )
            database.recycleBinDao().insert(row)
            favoriteDAO.deleteForConversation(id)
            conversationDAO.deleteById(id)
            messageFtsManager.enqueueConversation(id)
            row.summary()
        }

    internal suspend fun restoreTrashedConversation(id: String, allowedAssistantIds: Set<String>? = null): Conversation? =
        database.withTransaction {
            val dao = database.recycleBinDao()
            val row = dao.getById(id)?.takeIf { it.kind == RecycleBinKind.CONVERSATION } ?: return@withTransaction null
            if (allowedAssistantIds != null && row.assistantId !in allowedAssistantIds) return@withTransaction null
            val snapshot = JsonInstant.decodeFromString<TrashedConversation>(row.snapshotJson)
            val conversation = snapshot.conversation
            // A restored backup or a different live record with the same ID takes precedence.
            if (conversationDAO.existsById(conversation.id.toString())) return@withTransaction null
            insertConversation(conversation)
            favoriteDAO.restoreMissing(snapshot.favorites)
            dao.deleteById(id)
            conversation
        }

    internal suspend fun deleteOwnedConversation(id: String, owner: String): Int = database.withTransaction {
        check(conversationDAO.getConversationById(id)?.assistantId == owner)
        val count = messageNodeDAO.countOfConversation(id)
        favoriteDAO.deleteForConversation(id)
        conversationDAO.deleteById(id)
        messageFtsManager.enqueueConversation(id)
        count
    }

    suspend fun deleteConversation(conversation: Conversation, deleteFiles: Boolean = true) {
        // 获取完整的 Conversation（包含 messageNodes）以正确清理文件
        val fullConversation = if (conversation.messageNodes.isEmpty()) {
            getConversationById(conversation.id) ?: conversation
        } else {
            conversation
        }
        database.withTransaction {
            favoriteDAO.deleteForConversation(conversation.id.toString())
            // message_node 会通过 CASCADE 自动删除
            conversationDAO.deleteById(conversation.id.toString())
            messageFtsManager.enqueueConversation(conversation.id.toString())
        }
        if (deleteFiles) deleteUnreferencedChatFiles(fullConversation.files)
    }

    suspend fun searchMessages(keyword: String) = messageFtsManager.search(keyword)

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) =
        messageFtsManager.rebuildAllIndexes(onProgress)

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity {
        require(conversation.messageNodes.none { it.messages.any { message -> message.hasBase64Part() } })
        return conversationMetadataEntity(conversation)
    }

    private fun conversationMetadataEntity(conversation: Conversation): ConversationEntity =
        ConversationEntity(
            id = conversation.id.toString(),
            title = conversation.title,
            nodes = "[]",  // nodes 现在存储在单独的表中
            createAt = conversation.createAt.toEpochMilli(),
            updateAt = conversation.updateAt.toEpochMilli(),
            assistantId = conversation.assistantId.toString(),
            chatSuggestions = JsonInstant.encodeToString(conversation.chatSuggestions),
            isPinned = conversation.isPinned,
            customSystemPrompt = conversation.customSystemPrompt ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            compressedSummary = conversation.compressedSummary ?: "",
            compressedSummaryStateJson = conversation.compressedSummaryStateJson,
            compressionTimeMode = conversation.compressionTimeMode.name,
            compressionTimeModeConfirmed = conversation.compressionTimeModeConfirmed,
            compressionUndoSnapshot = conversation.compressionUndoSnapshot?.let(JsonInstant::encodeToString),
            compressedMessageNodeIds = JsonInstant.encodeToString(conversation.compressedMessageNodeIds),
            autoCompressConfig = conversation.autoCompressConfig?.let(JsonInstant::encodeToString) ?: "",
        )

    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>,
        hasUnloadedCompressedNodes: Boolean = false,
        unloadedCompressedNodeCount: Int = 0,
    ): Conversation {
        return Conversation(
            id = Uuid.parse(conversationEntity.id),
            title = conversationEntity.title,
            messageNodes = messageNodes.filter { it.messages.isNotEmpty() },
            createAt = Instant.ofEpochMilli(conversationEntity.createAt),
            updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
            assistantId = Uuid.parse(conversationEntity.assistantId),
            chatSuggestions = JsonInstant.decodeFromString(conversationEntity.chatSuggestions),
            isPinned = conversationEntity.isPinned,
            customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
            modeInjectionIds = JsonInstant.decodeFromString(conversationEntity.modeInjectionIds),
            lorebookIds = JsonInstant.decodeFromString(conversationEntity.lorebookIds),
            compressedSummary = conversationEntity.compressedSummary.ifEmpty { null },
            compressedSummaryStateJson = conversationEntity.compressedSummaryStateJson,
            compressionTimeMode = runCatching { CompressionTimeMode.valueOf(conversationEntity.compressionTimeMode) }
                .getOrDefault(CompressionTimeMode.REAL_TIME),
            compressionTimeModeConfirmed = conversationEntity.compressionTimeModeConfirmed,
            compressionUndoSnapshot = conversationEntity.compressionUndoSnapshot
                ?.let { runCatching { JsonInstant.decodeFromString<CompressionUndoSnapshot>(it) }.getOrNull() },
            compressedMessageNodeIds = JsonInstant.decodeFromString(conversationEntity.compressedMessageNodeIds),
            autoCompressConfig = conversationEntity.autoCompressConfig
                .takeIf { it.isNotBlank() }
                ?.let(JsonInstant::decodeFromString),
            hasUnloadedCompressedNodes = hasUnloadedCompressedNodes,
            unloadedCompressedNodeCount = unloadedCompressedNodeCount,
        ).normalizeCompressionState()
    }

    fun getPinnedConversations(): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations()
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    suspend fun togglePinStatus(conversationId: Uuid) {
        conversationDAO.updatePinStatus(
            id = conversationId.toString(),
            isPinned = !(getConversationById(conversationId)?.isPinned ?: false)
        )
    }

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            messageNodes = emptyList(),
        )
    }

    private suspend fun loadMessageNodes(conversationId: String, stats: HistoryReadStats? = null): LoadedMessageNodes {
        stats?.let { it.fullLoads++ }
        val favoriteNodeIds = stats.query { favoriteDAO.getFavoriteNodeIdsOfConversation(conversationId) }
            .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .toSet()

        return database.withTransaction {
            val nodes = mutableListOf<MessageNode>()
            val indices = mutableListOf<Int>()
            var offset = 0
            val pageSize = 64
            while (true) {
                // A partial conversation must never reach the full-replacement save path.
                val page = stats.query { messageNodeDAO.getNodesOfConversationPaged(conversationId, pageSize, offset) }
                if (page.isEmpty()) break
                page.forEach { entity ->
                    indices.add(entity.nodeIndex)
                    val messages = stats.decodeMessages(entity.messages)
                    val nodeId = Uuid.parse(entity.id)
                    nodes.add(
                        MessageNode(
                            id = nodeId,
                            messages = messages,
                            selectIndex = entity.selectIndex,
                            isFavorite = favoriteNodeIds.contains(nodeId)
                        )
                    )
                }
                offset += page.size
            }
            LoadedMessageNodes(nodes, indices.takeUnless { it.indices.all { i -> indices[i] == i } })
        }
    }

    private suspend fun saveMessageNodes(conversationId: String, nodes: List<MessageNode>) {
        messageNodeDAO.insertAll(messageNodesToEntities(conversationId, nodes))
    }

    private fun messageNodesToEntities(conversationId: String, nodes: List<MessageNode>): List<MessageNodeEntity> =
        nodes.mapIndexed { index, node -> messageNodeToEntity(conversationId, index, node) }

    private fun messageNodeToEntity(conversationId: String, index: Int, node: MessageNode): MessageNodeEntity {
        require(node.messages.none(UIMessage::hasBase64Part))
        return MessageNodeEntity(
            id = node.id.toString(),
            conversationId = conversationId,
            nodeIndex = index,
            messages = JsonInstant.encodeToString(node.messages),
            selectIndex = node.selectIndex,
            mcpTaskId = node.messages.getOrNull(node.selectIndex)?.mcpTaskRecord()?.taskId,
            mcpReplyTaskId = node.messages.getOrNull(node.selectIndex)?.mcpTaskReplySource()?.taskId,
        )
    }
}

private data class LoadedMessageNodes(val nodes: List<MessageNode>, val indices: List<Int>?)

// Only new tail rows have all hidden rows before them. Existing rows use the original DAO indices.
internal fun Conversation.storedNodeIndex(visibleTailIndex: Int): Int =
    visibleTailIndex + unloadedCompressedNodeCount

internal data class PersistedConversationNodes(
    val nodes: List<MessageNode>,
    val replacementToken: Any,
    // Null means all rows are loaded. Compressed rows may be interleaved with visible ones.
    val visibleIndices: List<Int>? = null,
    val nextIndex: Int = visibleIndices?.lastOrNull()?.plus(1) ?: nodes.size,
    val fullIndices: List<Int>? = null,
    val metadata: Conversation? = null,
)

// Full-history operations reuse physical slots after a sparse delete. Appends follow the last SQL row.
private fun List<Int>.slot(index: Int): Int =
    getOrNull(index) ?: ((lastOrNull() ?: -1) + 1 + index - size)

internal fun PersistedConversationNodes.afterVisibleChanges(
    conversation: Conversation,
    deletedId: Uuid?,
): PersistedConversationNodes {
    val indices = visibleIndices ?: fullIndices ?: nodes.indices.toList()
    check(indices.size == nodes.size)
    val current = conversation.messageNodes
    val kept = ArrayList<Int>(current.size)
    for ((i, node) in nodes.withIndex()) {
        if (node.id == deletedId) {
            check(node.id !in conversation.compressedMessageNodeIds)
            continue
        }
        check(current.getOrNull(kept.size)?.id == node.id)
        kept.add(indices[i])
    }
    var next = nextIndex
    while (kept.size < current.size) kept.add(next++)
    return copy(
        nodes = current,
        visibleIndices = kept.takeIf { visibleIndices != null },
        fullIndices = kept.takeIf { visibleIndices == null },
        nextIndex = next,
        metadata = conversation,
    )
}

internal fun Conversation.sameStoredMetadata(old: Conversation): Boolean =
    id == old.id && assistantId == old.assistantId && title == old.title && isPinned == old.isPinned &&
        createAt == old.createAt && customSystemPrompt == old.customSystemPrompt &&
        modeInjectionIds == old.modeInjectionIds && lorebookIds == old.lorebookIds &&
        sameCompressionMetadata(old)

private fun Conversation.sameCompressionMetadata(old: Conversation): Boolean =
    compressedSummary == old.compressedSummary && compressedSummaryStateJson == old.compressedSummaryStateJson &&
        compressionTimeMode == old.compressionTimeMode && compressionTimeModeConfirmed == old.compressionTimeModeConfirmed &&
        compressionUndoSnapshot == old.compressionUndoSnapshot && compressedMessageNodeIds == old.compressedMessageNodeIds &&
        autoCompressConfig == old.autoCompressConfig

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val createAt: Long,
    val updateAt: Long,
)

private inline fun <T> HistoryReadStats?.query(load: () -> T): T {
    if (this == null) return load()
    val start = android.os.SystemClock.elapsedRealtimeNanos()
    return load().also { dbNanos += android.os.SystemClock.elapsedRealtimeNanos() - start }
}

private fun HistoryReadStats?.decodeMessages(json: String): List<UIMessage> {
    if (this == null) return JsonInstant.decodeFromString(json)
    val start = android.os.SystemClock.elapsedRealtimeNanos()
    return JsonInstant.decodeFromString<List<UIMessage>>(json).also {
        decodeNanos += android.os.SystemClock.elapsedRealtimeNanos() - start
        rows++
    }
}
