package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.InputSchema
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.datastore.Settings
import java.util.Locale

internal data class ToolSearchDocument(
    val serverId: String,
    val serverName: String,
    val toolName: String,
    val description: String,
    val nameTokens: String,
    val serverNameTokens: String,
    val paramKeyTokens: String,
) {
    val documentId: String get() = "${serverId.length}:$serverId${toolName.length}:$toolName"
}

internal data class ToolSearchMatch(
    val document: ToolSearchDocument,
    val rank: Int,
    val usedFallback: Boolean,
)

class ToolSearchIndex internal constructor(
    private val database: AppDatabase,
    private val semanticSearch: McpToolSemanticSearch? = null,
) {
    private val mutex = Mutex()

    @Volatile
    private var indexedDocuments: List<ToolSearchDocument> = emptyList()

    private val db get() = database.openHelper.writableDatabase

    suspend fun rebuild(servers: List<McpServerConfig>) = withContext(Dispatchers.IO) {
        val documents = documentsFor(servers)
        mutex.withLock {
            val database = db
            database.beginTransaction()
            try {
                database.execSQL("DELETE FROM mcp_tool_fts")
                documents.forEach { document ->
                    database.execSQL(
                        """
                        INSERT INTO mcp_tool_fts(
                            tool_name_tokens, server_name, description, param_keys,
                            document_id, server_id, tool_name
                        ) VALUES (?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                        arrayOf(
                            document.nameTokens + " " + document.toolName,
                            document.serverNameTokens,
                            document.description,
                            document.paramKeyTokens,
                            document.documentId,
                            document.serverId,
                            document.toolName,
                        ),
                    )
                }
                database.setTransactionSuccessful()
                indexedDocuments = documents
            } finally {
                database.endTransaction()
            }
        }
    }

    internal suspend fun search(
        query: String,
        allowedDocumentIds: Set<String> = emptySet(),
        limit: Int = 6,
        settings: Settings? = null,
        chatModel: Model? = null,
    ): List<ToolSearchMatch> = withContext(Dispatchers.IO) {
        if (query.isBlank() || limit <= 0) return@withContext emptyList()

        val searchSnapshot = indexedDocuments.filter {
            allowedDocumentIds.isEmpty() || it.documentId in allowedDocumentIds
        }
        if (searchSnapshot.isEmpty()) return@withContext emptyList()
        val config = settings?.mcpToolSemanticConfig
        val semanticEnabled = config?.enabled == true
        val lexicalLimit = if (semanticEnabled) {
            MAX_SEMANTIC_CANDIDATES
        } else {
            limit
        }
        val lexicalMatches = searchLexically(query, searchSnapshot, lexicalLimit)

        if (settings != null && semanticEnabled) {
            val semanticCandidates = if (searchSnapshot.size <= MAX_SEMANTIC_CANDIDATES) {
                searchSnapshot
            } else {
                val lexicalDocuments = lexicalMatches.map { it.document }
                val lexicalIds = lexicalDocuments.mapTo(mutableSetOf(), ToolSearchDocument::documentId)
                (lexicalDocuments + searchSnapshot.filterNot { it.documentId in lexicalIds })
                    .take(MAX_SEMANTIC_CANDIDATES)
            }
            semanticSearch?.search(
                query = query,
                candidateDocuments = semanticCandidates,
                limit = limit,
                settings = settings,
                currentChatModel = chatModel,
            )
                ?.let { return@withContext it }
        }

        lexicalMatches.take(limit)
    }

    private suspend fun searchLexically(
        query: String,
        allowed: List<ToolSearchDocument>,
        limit: Int,
    ): List<ToolSearchMatch> = mutex.withLock {
        if (allowed.isEmpty()) return@withLock emptyList()
        val allowedById = allowed.associateBy { it.documentId }
        val rankedIds = runCatching {
            val cursor = db.query(
                """
                SELECT document_id
                FROM mcp_tool_fts
                WHERE mcp_tool_fts MATCH jieba_query(?)
                ORDER BY bm25(mcp_tool_fts, 8.0, 4.0, 2.0, 1.0)
                """.trimIndent(),
                arrayOf(query),
            )
            cursor.use {
                buildList {
                    while (it.moveToNext()) add(it.getString(0))
                }
            }
        }.getOrDefault(emptyList())

        rankByBm25Order(allowedById, rankedIds, limit)
            .ifEmpty { fallbackSearch(query, allowed, limit) }
    }

    companion object {
        internal const val MAX_SEMANTIC_CANDIDATES = 32

        internal fun documentsFor(servers: List<McpServerConfig>): List<ToolSearchDocument> =
            servers.asSequence()
                .filter { it.commonOptions.enable }
                .flatMap { server ->
                    server.commonOptions.tools.asSequence()
                        .filter { it.enable }
                        .map { tool -> server.toSearchDocument(tool) }
                }
                .toList()

        internal fun splitIdentifier(value: String): String {
            val separated = value
                .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
                .replace(Regex("([A-Z])([A-Z][a-z])"), "$1 $2")
                .replace(Regex("[_-]+"), " ")
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
                .lowercase(Locale.ROOT)
            return separated.split(Regex("\\s+")).filter { it.isNotBlank() }.joinToString(" ")
        }

        internal fun rankByBm25Order(
            allowedById: Map<String, ToolSearchDocument>,
            bm25DocumentIds: List<String>,
            limit: Int,
        ): List<ToolSearchMatch> {
            val seen = mutableSetOf<String>()
            return bm25DocumentIds.asSequence()
                .filter { it in allowedById && seen.add(it) }
                .take(limit)
                .mapIndexed { index, id ->
                    ToolSearchMatch(allowedById.getValue(id), index, usedFallback = false)
                }
                .toList()
        }

        internal fun fallbackSearch(
            query: String,
            documents: List<ToolSearchDocument>,
            limit: Int,
        ): List<ToolSearchMatch> {
            val normalizedQuery = splitIdentifier(query)
            val queryParts = normalizedQuery.split(' ').filter { it.isNotBlank() }
            if (queryParts.isEmpty()) return emptyList()

            return documents.mapNotNull { document ->
                val name = document.nameTokens.lowercase(Locale.ROOT)
                val searchable = listOf(
                    name,
                    document.serverNameTokens,
                    document.description,
                    document.paramKeyTokens,
                ).joinToString(" ").lowercase(Locale.ROOT)
                val substringHit = searchable.contains(query.lowercase(Locale.ROOT))
                val prefixHits = queryParts.count { part ->
                    name.split(' ').any { token -> token.startsWith(part) }
                }
                val tokenHits = queryParts.count { part -> searchable.contains(part) }
                val allTokensHit = tokenHits == queryParts.size
                if (!substringHit && prefixHits == 0 && !allTokensHit) {
                    null
                } else {
                    val score = (if (substringHit) 4 else 0) +
                        prefixHits * 2 +
                        tokenHits
                    score to document
                }
            }.sortedWith(
                compareByDescending<Pair<Int, ToolSearchDocument>> { it.first }
                    .thenBy { it.second.serverName.lowercase(Locale.ROOT) }
                    .thenBy { it.second.toolName.lowercase(Locale.ROOT) },
            ).take(limit).mapIndexed { index, (_, document) ->
                ToolSearchMatch(document, index, usedFallback = true)
            }
        }

        private fun McpServerConfig.toSearchDocument(tool: McpTool): ToolSearchDocument {
            val paramKeys = (tool.inputSchema as? InputSchema.Obj)?.properties
                ?.entries
                ?.joinToString(" ") { (key, value) ->
                    val description = (value as? JsonObject)
                        ?.get("description")
                        ?.jsonPrimitive
                        ?.contentOrNull
                        .orEmpty()
                    listOf(splitIdentifier(key), description).filter { it.isNotBlank() }.joinToString(" ")
                }
                .orEmpty()

            return ToolSearchDocument(
                serverId = id.toString(),
                serverName = commonOptions.name,
                toolName = tool.name,
                description = tool.description.orEmpty(),
                nameTokens = splitIdentifier(tool.name),
                serverNameTokens = splitIdentifier(commonOptions.name),
                paramKeyTokens = paramKeys,
            )
        }
    }
}
