package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import me.rerere.common.cache.Base64JsonKeyCodec
import me.rerere.common.cache.LruCache
import me.rerere.common.cache.PerKeyFileCacheStore
import okio.ByteString.Companion.encodeUtf8
import java.io.File

internal class McpToolEmbeddingCache(directory: File) {
    private val vectors = LruCache(
        capacity = 128,
        store = PerKeyFileCacheStore(
            dir = directory.resolve("mcp_tool_embeddings_v1"),
            keyCodec = Base64JsonKeyCodec(String.serializer()),
            valueSerializer = CachedVector.serializer(),
        ),
    )

    fun read(input: ToolEmbeddingInput): List<Float>? =
        vectors.get(input.cacheKey)?.takeIf { it.textHash == input.textHash }?.values

    fun write(input: ToolEmbeddingInput, vector: List<Float>) {
        vectors.put(input.cacheKey, CachedVector(input.textHash, vector))
    }

    @Serializable
    private data class CachedVector(val textHash: String, val values: List<Float>)
}

internal class ToolEmbeddingInput(routeKey: String, documentId: String, val text: String) {
    val cacheKey = "$routeKey:$documentId".embeddingHash()
    val textHash = text.embeddingHash()
}

internal fun String.embeddingHash(): String = encodeUtf8().sha256().hex()
