package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.InputSchema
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
    private var indexedDocuments: Map<String, ToolSearchDocument>? = null

    private val db get() = database.openHelper.writableDatabase

    suspend fun rebuild(currentServers: () -> List<McpServerConfig>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            // Settings observation and MCP sync can both request a rebuild for the same change.
            val documents = documentsFor(currentServers()).associateBy { it.documentId }
            if (documents == indexedDocuments) return@withLock false
            val database = db
            database.beginTransaction()
            try {
                database.execSQL("DELETE FROM mcp_tool_fts")
                documents.values.forEach { document ->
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
            } finally {
                database.endTransaction()
            }
            indexedDocuments = documents
            true
        }
    }

    internal suspend fun search(
        query: String,
        allowedDocumentIds: Set<String> = emptySet(),
        limit: Int = 6,
        settings: Settings? = null,
    ): List<ToolSearchMatch> = withContext(Dispatchers.IO) {
        if (query.isBlank() || limit <= 0) return@withContext emptyList()

        val searchSnapshot = indexedDocuments.orEmpty().values.filter {
            allowedDocumentIds.isEmpty() || it.documentId in allowedDocumentIds
        }
        if (searchSnapshot.isEmpty()) return@withContext emptyList()
        if (settings?.mcpToolSemanticConfig?.enabled == true) {
            semanticSearch?.search(
                query = query,
                candidateDocuments = searchSnapshot,
                limit = limit,
                settings = settings,
            )
                ?.takeIf { it.isNotEmpty() }
                ?.let { return@withContext it }
        }

        searchLexically(query, searchSnapshot, limit)
    }

    // Only model-initiated searches may send a query to the configured embedding provider.
    internal suspend fun searchForPreload(
        query: String,
        candidates: List<ToolSearchDocument>,
        limit: Int,
    ): List<ToolSearchMatch> = withContext(Dispatchers.IO) {
        val keyword = preloadKeyword(query, candidates) ?: return@withContext emptyList()
        currentCoroutineContext().ensureActive()
        searchLexically(keyword, candidates, limit)
    }

    private suspend fun searchLexically(
        query: String,
        allowed: List<ToolSearchDocument>,
        limit: Int,
    ): List<ToolSearchMatch> = mutex.withLock {
        if (allowed.isEmpty()) return@withLock emptyList()
        val allowedById = allowed.associateBy { it.documentId }
        val matches = runCatching {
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
                val rankedIds = generateSequence { if (it.moveToNext()) it.getString(0) else null }
                rankByBm25Order(allowedById, rankedIds, limit)
            }
        }.getOrDefault(emptyList())

        matches.ifEmpty { fallbackSearch(query, allowed, limit) }
    }

    companion object {
        private val preloadWords = Regex("""(?=([\u3400-\u9fff]{2}))|[\p{L}\p{N}&&[^\u3400-\u9fff]]{3,}""")
        private val commonWords = setOf(
            "the", "and", "for", "with", "can", "you", "this", "that", "please", "use", "get",
            "what", "how", "are", "does", "help", "from", "your", "have", "not", "about",
            "帮我", "一下", "可以", "请问", "这个", "一个", "使用", "查询", "获取", "工具",
        )

        private fun terms(text: String) = preloadWords.findAll(text).map { it.groups[1]?.value ?: it.value }

        // Whole user sentences often contain arguments absent from the index (e.g. a city name).
        // Prefer the most specific shared term and leave ranking of the matching tools to BM25.
        internal fun preloadKeyword(query: String, candidates: List<ToolSearchDocument>): String? {
            val words = terms(splitIdentifier(query))
                .filterNot { it in commonWords || it.all(Char::isDigit) }
                .distinct().take(32).toList()
            if (words.isEmpty()) return null
            val counts = IntArray(words.size)
            candidates.forEach { doc ->
                val text = doc.nameTokens + " " + doc.description.take(256).lowercase(Locale.ROOT)
                if (words.none { it in text }) return@forEach
                val docTerms = terms(text).toSet()
                words.forEachIndexed { index, word -> if (word in docTerms) counts[index]++ }
            }
            return words.indices.filter { counts[it] > 0 }
                .minByOrNull { counts[it] }?.let { words[it] }
        }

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
            bm25DocumentIds: Sequence<String>,
            limit: Int,
        ): List<ToolSearchMatch> {
            val seen = mutableSetOf<String>()
            return bm25DocumentIds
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
