package me.rerere.rikkahub.data.ai.tools

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.GoogleAuthType
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.McpToolEmbeddingConfig
import me.rerere.rikkahub.data.datastore.Settings
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

private const val TAG = "McpToolEmbeddingSearch"
private const val OPENAI_DEFAULT_MODEL = "text-embedding-3-small"
private const val GOOGLE_DEFAULT_MODEL = "gemini-embedding-001"
private const val MAX_CACHED_DOCUMENT_VECTORS = 1024
private const val EMBEDDING_BATCH_SIZE = 64
private const val MAX_DOCUMENT_TEXT_LENGTH = 4000
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
private val searchJson = Json { ignoreUnknownKeys = true }

internal sealed interface McpToolEmbeddingEndpoint {
    val modelId: String
    val apiKey: String
    val baseUrl: String
    val cacheIdentity: String

    data class OpenAiCompatible(
        override val modelId: String,
        override val apiKey: String,
        override val baseUrl: String,
    ) : McpToolEmbeddingEndpoint {
        override val cacheIdentity: String = "openai:$baseUrl:$modelId"
    }

    data class GoogleApiKey(
        override val modelId: String,
        override val apiKey: String,
        override val baseUrl: String,
    ) : McpToolEmbeddingEndpoint {
        override val cacheIdentity: String = "google:$baseUrl:$modelId"
    }
}

internal fun resolveMcpToolEmbeddingEndpoint(settings: Settings): McpToolEmbeddingEndpoint? {
    val config = settings.mcpToolEmbeddingConfig
    if (!config.enabled) return null

    if (config.useSeparateApi) {
        return endpointFor(config.baseUrl, config.apiKey, config.modelId)
    }

    val compressionApi = settings.compressOpenAIConfig
    if (compressionApi.enabled) {
        return endpointFor(compressionApi.baseUrl, compressionApi.apiKey, config.modelId)
    }

    val selectedModelId = settings.compressModelId ?: settings.chatModelId
    val provider = settings.providers.firstOrNull { setting ->
        setting.models.any { model -> model.id == selectedModelId }
    }
    return when (provider) {
        is ProviderSetting.OpenAI -> {
            if (provider.authType != OpenAIAuthType.API_KEY) null
            else endpointFor(provider.baseUrl, provider.apiKey, config.modelId)
        }

        is ProviderSetting.Google -> {
            if (provider.authType != GoogleAuthType.API_KEY || provider.vertexAI || provider.useServiceAccount) null
            else endpointFor(provider.baseUrl, provider.apiKey, config.modelId)
        }

        else -> null
    }
}

private fun endpointFor(
    baseUrl: String,
    apiKey: String,
    configuredModelId: String,
): McpToolEmbeddingEndpoint? {
    val httpUrl = baseUrl.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
    val normalizedBase = httpUrl.toString().trimEnd('/')
    val modelId = configuredModelId.trim().ifEmpty {
        if (httpUrl.host.equals("generativelanguage.googleapis.com", ignoreCase = true)) {
            GOOGLE_DEFAULT_MODEL
        } else {
            OPENAI_DEFAULT_MODEL
        }
    }
    return if (httpUrl.host.equals("generativelanguage.googleapis.com", ignoreCase = true)) {
        McpToolEmbeddingEndpoint.GoogleApiKey(modelId, apiKey.trim(), normalizedBase)
    } else {
        McpToolEmbeddingEndpoint.OpenAiCompatible(modelId, apiKey.trim(), normalizedBase)
    }
}

internal class McpToolEmbeddingSearch(connectionPool: ConnectionPool) {
    private val client = OkHttpClient.Builder()
        .connectionPool(connectionPool)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    private val cacheMutex = Mutex()
    private val documentVectors = object : LinkedHashMap<EmbeddingCacheKey, FloatArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<EmbeddingCacheKey, FloatArray>?): Boolean =
            size > MAX_CACHED_DOCUMENT_VECTORS
    }

    suspend fun search(
        query: String,
        documents: List<ToolSearchDocument>,
        limit: Int,
        settings: Settings,
    ): List<ToolSearchMatch>? = withContext(Dispatchers.IO) {
        if (query.isBlank() || documents.isEmpty() || limit <= 0) return@withContext null
        val endpoint = resolveMcpToolEmbeddingEndpoint(settings) ?: return@withContext null
        if (endpoint.apiKey.isBlank()) return@withContext null

        runCatching {
            cacheMutex.withLock {
                val queryVector = embed(endpoint, listOf(query.take(MAX_DOCUMENT_TEXT_LENGTH)))
                    .singleOrNull()
                    ?: return@withLock null
                val texts = documents.associate { it.documentId to it.embeddingText() }
                val vectorsForQuery = mutableMapOf<String, FloatArray>()
                val missing = documents.mapNotNull { document ->
                    val text = texts.getValue(document.documentId)
                    val key = EmbeddingCacheKey(endpoint.cacheIdentity, document.documentId, text)
                    documentVectors[key]?.let { vector -> vectorsForQuery[document.documentId] = vector }
                    if (document.documentId in vectorsForQuery) null else document to key
                }

                missing.chunked(EMBEDDING_BATCH_SIZE).forEach { batch ->
                    val vectors = embed(endpoint, batch.map { (document, _) -> texts.getValue(document.documentId) })
                    if (vectors.size != batch.size) return@withLock null
                    batch.zip(vectors).forEach { (entry, vector) ->
                        val (document, key) = entry
                        vectorsForQuery[document.documentId] = vector
                        documentVectors[key] = vector
                    }
                }

                rankByCosine(queryVector, documents, vectorsForQuery, limit)
            }
        }.onFailure { error ->
            Log.w(TAG, "Embedding search unavailable (${error.javaClass.simpleName})")
        }.getOrNull()
    }

    private fun embed(endpoint: McpToolEmbeddingEndpoint, inputs: List<String>): List<FloatArray> {
        if (inputs.isEmpty()) return emptyList()
        val (url, requestJson) = when (endpoint) {
            is McpToolEmbeddingEndpoint.OpenAiCompatible -> {
                val body = buildJsonObject {
                    put("model", endpoint.modelId)
                    put("input", JsonArray(inputs.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                }
                val url = endpoint.baseUrl.trimEnd('/') + "/embeddings"
                url to body.toString()
            }

            is McpToolEmbeddingEndpoint.GoogleApiKey -> {
                val baseUrl = endpoint.baseUrl.toHttpUrlOrNull()
                    ?: error("Invalid Google embedding base URL")
                val modelId = endpoint.modelId.removePrefix("models/")
                val url = baseUrl.newBuilder()
                    .addPathSegments("models/$modelId:batchEmbedContents")
                    .build()
                val requests = buildJsonArray {
                    inputs.forEach { text ->
                        add(buildJsonObject {
                            put("model", "models/$modelId")
                            put("content", buildJsonObject {
                                put("parts", buildJsonArray {
                                    add(buildJsonObject { put("text", text) })
                                })
                            })
                        })
                    }
                }
                url.toString() to buildJsonObject { put("requests", requests) }.toString()
            }
        }

        val requestBuilder = Request.Builder()
            .url(url)
            .post(requestJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
        when (endpoint) {
            is McpToolEmbeddingEndpoint.OpenAiCompatible -> requestBuilder.header("Authorization", "Bearer ${endpoint.apiKey}")
            is McpToolEmbeddingEndpoint.GoogleApiKey -> requestBuilder.header("x-goog-api-key", endpoint.apiKey)
        }

        return client.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) error("Embedding API returned HTTP ${response.code}")
            val responseText = response.body?.string().orEmpty()
            val root = searchJson.parseToJsonElement(responseText).jsonObject
            val entries = when (endpoint) {
                is McpToolEmbeddingEndpoint.OpenAiCompatible -> root["data"]?.jsonArray.orEmpty()
                is McpToolEmbeddingEndpoint.GoogleApiKey -> root["embeddings"]?.jsonArray.orEmpty()
            }
            val vectors = entries.mapIndexedNotNull { index, entry ->
                val obj = entry.jsonObject
                val vectorElement = when (endpoint) {
                    is McpToolEmbeddingEndpoint.OpenAiCompatible -> obj["embedding"]
                    is McpToolEmbeddingEndpoint.GoogleApiKey -> obj["values"]
                } ?: return@mapIndexedNotNull null
                val vector = vectorElement.jsonArray.toFloatArrayOrNull() ?: return@mapIndexedNotNull null
                val responseIndex = obj["index"]?.jsonPrimitive?.intOrNull ?: index
                responseIndex to vector
            }
            if (vectors.size != inputs.size) error("Embedding API returned an incomplete vector batch")
            vectors.sortedBy { it.first }.map { it.second }
        }
    }

    private data class EmbeddingCacheKey(
        val endpoint: String,
        val documentId: String,
        val content: String,
    )

    companion object {
        internal fun rankByCosine(
            query: FloatArray,
            documents: List<ToolSearchDocument>,
            vectorsByDocumentId: Map<String, FloatArray>,
            limit: Int,
        ): List<ToolSearchMatch> {
            if (query.isEmpty() || limit <= 0) return emptyList()
            return documents.mapNotNull { document ->
                val vector = vectorsByDocumentId[document.documentId] ?: return@mapNotNull null
                cosineSimilarity(query, vector)?.let { it to document }
            }.sortedWith(
                compareByDescending<Pair<Float, ToolSearchDocument>> { it.first }
                    .thenBy { it.second.serverName.lowercase() }
                    .thenBy { it.second.toolName.lowercase() },
            ).take(limit).mapIndexed { index, (_, document) ->
                ToolSearchMatch(document, rank = index, usedFallback = false)
            }
        }

        internal fun cosineSimilarity(left: FloatArray, right: FloatArray): Float? {
            if (left.isEmpty() || left.size != right.size) return null
            var dot = 0.0
            var leftSquared = 0.0
            var rightSquared = 0.0
            for (index in left.indices) {
                val a = left[index].toDouble()
                val b = right[index].toDouble()
                if (!a.isFinite() || !b.isFinite()) return null
                dot += a * b
                leftSquared += a * a
                rightSquared += b * b
            }
            if (leftSquared == 0.0 || rightSquared == 0.0) return null
            return (dot / (kotlin.math.sqrt(leftSquared) * kotlin.math.sqrt(rightSquared))).toFloat()
        }

        private fun ToolSearchDocument.embeddingText(): String = buildString {
            append("Tool: ")
            append(toolName)
            append("\nServer: ")
            append(serverName)
            if (description.isNotBlank()) {
                append("\nDescription: ")
                append(description)
            }
            if (paramKeyTokens.isNotBlank()) {
                append("\nParameters: ")
                append(paramKeyTokens)
            }
        }.take(MAX_DOCUMENT_TEXT_LENGTH)

        private fun JsonArray.toFloatArrayOrNull(): FloatArray? {
            val floats = FloatArray(size)
            forEachIndexed { index, value ->
                floats[index] = value.jsonPrimitive.contentOrNull?.toFloatOrNull() ?: return null
            }
            return floats
        }
    }
}
