package me.rerere.rikkahub.data.repository

import android.net.Uri
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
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

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString())
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = titleKeyword
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    fun searchConversations(titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversations(titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsPaging(titleKeyword: String): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.searchConversationsPaging(titleKeyword) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun searchConversationsOfAssistant(assistantId: Uuid, titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversationsOfAssistant(assistantId.toString(), titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsOfAssistantPaging(assistantId: Uuid, titleKeyword: String): Flow<PagingData<Conversation>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                initialLoadSize = INITIAL_LOAD_SIZE,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                conversationDAO.searchConversationsOfAssistantPaging(
                    assistantId.toString(),
                    titleKeyword
                )
            }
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
            val baseline = persistedNodes(conversation).takeIf {
                stored.hasCanonicalOrder && conversation.messageNodes.size == stored.nodes.size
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
        val missingTail = hiddenLastTurn(visibleNodes, indices, meta.size) {
            messageNodeDAO.lastChatMessage(entity.id) { true }
        }
        conversation.copy(
            unloadedGapsBefore = conversation.messageNodes.gapsFromStoredIndices(indices),
            unloadedReplyPositions = history.archivedReplies,
            storedNodeOrder = meta.map { Uuid.parse(it.id) },
            unloadedTailPosition = visibleNodes.size,
            unloadedLastTurn = missingTail,
        ) to PersistedConversationNodes(conversation.messageNodes, replacementToken, indices)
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
        persistedNodes(conversation)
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
        persistedNodes(conversation)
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
    ) {
        val conversationId = conversation.id.toString()
        check(!conversation.hasUnloadedCompressedNodes)
        val plan = if (baseline != null && baseline.visibleIndices == null && baseline.replacementToken === replacementToken) {
            createMessageNodeSyncPlan(baseline.nodes, conversation.messageNodes) { index, node ->
                messageNodeToEntity(conversationId, index, node)
            }
        } else {
            createMessageNodeSyncPlan(
                currentNodes = messageNodeDAO.getNodesOfConversation(conversationId),
                updatedNodes = messageNodesToEntities(conversationId, conversation.messageNodes),
            )
        }

        conversationDAO.update(conversationMetadataEntity(conversation))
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
    }

    // Only update known visible rows or add new tail rows. Hidden rows never enter a deletion diff.
    internal suspend fun saveVisibleChanges(
        conversation: Conversation,
        baseline: PersistedConversationNodes,
    ): PersistedConversationNodes = database.withTransaction {
        val indices = checkNotNull(baseline.visibleIndices)
        val nodes = conversation.messageNodes
        val id = conversation.id.toString()
        check(conversation.hasUnloadedCompressedNodes && baseline.replacementToken === replacementToken)
        check(indices.size == baseline.nodes.size && nodes.size >= indices.size)
        check(conversationDAO.existsById(id))
        val updates = mutableListOf<MessageNodeEntity>()
        val inserts = mutableListOf<MessageNodeEntity>()
        nodes.forEachIndexed { index, node ->
            if (index < indices.size) {
                val previous = baseline.nodes[index]
                check(node.id == previous.id)
                if (node !== previous && node != previous) {
                    updates += messageNodeToEntity(id, indices[index], node)
                }
            } else {
                inserts += messageNodeToEntity(id, conversation.storedNodeIndex(index), node)
            }
        }
        conversationDAO.update(conversationMetadataEntity(conversation))
        if (updates.isNotEmpty()) messageNodeDAO.updateAll(updates)
        if (inserts.isNotEmpty()) messageNodeDAO.insertNewAll(inserts)
        if (updates.isNotEmpty() || inserts.isNotEmpty()) {
            messageFtsManager.enqueueUpdate(
                id, MessageFtsChanges(
                    added = inserts.mapTo(mutableSetOf(), MessageNodeEntity::id),
                    touched = updates.mapTo(mutableSetOf(), MessageNodeEntity::id),
                ),
            )
        }
        baseline.copy(nodes = nodes, visibleIndices = indices + inserts.map { it.nodeIndex })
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
            val tail = conversation.storedNodeIndex(conversation.messageNodes.lastIndex)
            val entity = messageNodeToEntity(conversationId, tail, node)
            if (indices != null) {
                check(indices.size == conversation.messageNodes.lastIndex && conversationDAO.existsById(conversationId))
            }
            conversationDAO.update(conversationMetadataEntity(conversation))
            messageNodeDAO.insertNewAll(listOf(entity))
            messageFtsManager.enqueueUpdate(conversationId, MessageFtsChanges(added = setOf(entity.id)))
            if (indices != null) {
                return@withTransaction baseline.copy(nodes = conversation.messageNodes, visibleIndices = indices + tail)
            }
        } else {
            check(indices == null)
            updateConversationInTransaction(conversation, baseline = null)
        }
        persistedNodes(conversation)
    }

    private fun persistedNodes(conversation: Conversation) =
        PersistedConversationNodes(conversation.messageNodes, replacementToken)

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
            conversationDAO.delete(
                conversationToConversationEntity(conversation)
            )
            messageFtsManager.enqueueConversation(conversation.id.toString())
        }
        if (deleteFiles) deleteUnreferencedChatFiles(fullConversation.files)
    }

    suspend fun searchMessages(keyword: String) = messageFtsManager.search(keyword)

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) =
        messageFtsManager.rebuildAllIndexes(onProgress)

    suspend fun deleteConversationOfAssistant(assistantId: Uuid) {
        getConversationsOfAssistant(assistantId).first().forEach { conversation ->
            deleteConversation(conversation)
        }
    }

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
            var hasCanonicalOrder = true
            var offset = 0
            val pageSize = 64
            while (true) {
                // A partial conversation must never reach the full-replacement save path.
                val page = stats.query { messageNodeDAO.getNodesOfConversationPaged(conversationId, pageSize, offset) }
                if (page.isEmpty()) break
                page.forEach { entity ->
                    if (entity.nodeIndex != nodes.size) hasCanonicalOrder = false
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
            LoadedMessageNodes(nodes, hasCanonicalOrder)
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

private data class LoadedMessageNodes(val nodes: List<MessageNode>, val hasCanonicalOrder: Boolean)

// Only new tail rows have all hidden rows before them. Existing rows use the original DAO indices.
internal fun Conversation.storedNodeIndex(visibleTailIndex: Int): Int =
    visibleTailIndex + unloadedCompressedNodeCount

internal data class PersistedConversationNodes(
    val nodes: List<MessageNode>,
    val replacementToken: Any,
    // Null means all rows are loaded. Compressed rows may be interleaved with visible ones.
    val visibleIndices: List<Int>? = null,
)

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

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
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
