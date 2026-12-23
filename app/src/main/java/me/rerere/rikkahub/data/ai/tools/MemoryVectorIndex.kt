package me.rerere.rikkahub.data.ai.tools

import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import me.rerere.ai.provider.ProviderManager
import me.rerere.common.cache.Base64JsonKeyCodec
import me.rerere.common.cache.CacheEntry
import me.rerere.common.cache.PerKeyFileCacheStore
import me.rerere.rikkahub.data.ai.tools.McpToolSemanticSearch.Companion.cacheRouteKey
import me.rerere.rikkahub.data.model.PromptInjection.RegexInjection

internal class MemoryVectorIndex(directory: File) {
    // Direct per-key storage: the MCP tool LRU must not evict memory vectors.
    private val store = PerKeyFileCacheStore(
        directory.resolve("emergent_memory_embeddings_v1"),
        Base64JsonKeyCodec(String.serializer()), ListSerializer(Float.serializer()),
    )

    suspend fun search(
        query: String, entries: List<RegexInjection>, target: McpToolSemanticTarget, providers: ProviderManager,
    ): List<RegexInjection> {
        val provider = providers.getProviderByType(target.providerSetting)
        return rank(query, entries, target.cacheRouteKey()) { McpToolSemanticSearch.embed(provider, target, it) }
    }

    internal suspend fun rank(
        query: String, entries: List<RegexInjection>, route: String, embed: suspend (List<String>) -> List<List<Float>>,
    ): List<RegexInjection> {
        val q = embed(listOf(query)).single()
        val norm = requireNotNull(vectorNorm(q))
        val scores = mutableListOf<Pair<RegexInjection, Double>>()
        fun score(entry: RegexInjection, vector: List<Float>) {
            val product = q.indices.sumOf { q[it].toDouble() * vector[it] }
            scores += entry to product / (norm * requireNotNull(vectorNorm(vector)))
        }
        val missing = mutableListOf<Pair<RegexInjection, ToolEmbeddingInput>>()
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val input = ToolEmbeddingInput(route, entry.id.toString(), entry.name + "\n" + entry.keywords.joinToString())
            val cached = store.loadEntry(input.cacheKey + input.textHash)?.value
            if (cached == null || cached.size != q.size || vectorNorm(cached) == null) missing += entry to input
            else score(entry, cached)
        }
        // Commit completed batches immediately so cold libraries can warm up across short deadlines.
        for (batch in missing.chunked(10)) {
            currentCoroutineContext().ensureActive()
            val vectors = embed(batch.map { it.second.text })
            batch.forEachIndexed { index, (entry, input) ->
                val vector = vectors[index]
                require(vector.size == q.size)
                score(entry, vector)
                store.saveEntry(input.cacheKey + input.textHash, CacheEntry(vector))
            }
        }
        return scores.sortedByDescending { it.second }.take(20).map { it.first }
    }
}
