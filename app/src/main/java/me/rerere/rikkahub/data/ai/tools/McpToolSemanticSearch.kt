package me.rerere.rikkahub.data.ai.tools

import android.util.Log
import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ModelRegistry
import me.rerere.rikkahub.data.datastore.McpToolSemanticConfig
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import kotlin.math.sqrt

private const val TAG = "McpToolSemanticSearch"
// DashScope's OpenAI compatible endpoint accepts at most ten inputs for some supported models.
private const val EMBEDDING_BATCH_SIZE = 10

internal data class McpToolSemanticTarget(
    val model: Model,
    val providerSetting: ProviderSetting.OpenAI,
)

internal fun Model.isMcpEmbeddingModel(): Boolean =
    type == ModelType.EMBEDDING || ModelRegistry.isTextEmbeddingModel(modelId)

internal fun ProviderSetting.supportsMcpEmbeddings(): Boolean =
    this is ProviderSetting.OpenAI && enabled && authType == OpenAIAuthType.API_KEY

internal fun Settings.findSelectedMcpToolSemanticModel(): Model? =
    mcpToolSemanticConfig.modelUuid?.let(this::findModelById)?.takeIf {
        it.isMcpEmbeddingModel() &&
            it.findProvider(providers, checkOverwrite = false)?.supportsMcpEmbeddings() == true &&
            it.findProvider(providers)?.supportsMcpEmbeddings() == true
    }

internal fun McpToolSemanticConfig.selectedEmbeddingModelId(): String =
    embeddingModelId?.trim() ?: sequenceOf(chatModelId, legacyModelId, legacySelectedModelId)
        .map(String::trim)
        .firstOrNull(ModelRegistry::isTextEmbeddingModel).orEmpty()

internal fun resolveMcpToolSemanticTarget(settings: Settings): McpToolSemanticTarget? {
    val config = settings.mcpToolSemanticConfig
    if (!config.enabled) return null

    if (config.useSeparateApi) {
        val modelId = config.selectedEmbeddingModelId()
        if (modelId.isBlank() || config.baseUrl.isBlank()) return null
        return McpToolSemanticTarget(
            model = Model(modelId = modelId, type = ModelType.EMBEDDING),
            providerSetting = ProviderSetting.OpenAI(
                name = "MCP semantic search",
                apiKey = config.apiKey,
                baseUrl = config.baseUrl.trim(),
            ),
        )
    }

    val model = settings.findSelectedMcpToolSemanticModel() ?: return null
    val providerSetting = model.findProvider(settings.providers) as? ProviderSetting.OpenAI ?: return null
    return McpToolSemanticTarget(model.copy(type = ModelType.EMBEDDING), providerSetting)
}

internal class McpToolSemanticSearch(
    private val providerFor: (ProviderSetting.OpenAI) -> Provider<ProviderSetting.OpenAI>,
) {
    suspend fun search(
        query: String,
        candidateDocuments: List<ToolSearchDocument>,
        limit: Int,
        settings: Settings,
    ): List<ToolSearchMatch>? {
        if (query.isBlank() || candidateDocuments.isEmpty() || limit <= 0) return null
        val target = resolveMcpToolSemanticTarget(settings) ?: return null
        return try {
            val provider = providerFor(target.providerSetting)
            val inputs = listOf(query.take(500)) + candidateDocuments.map(::embeddingText)
            val embeddings = inputs.chunked(EMBEDDING_BATCH_SIZE).flatMap { batch ->
                provider.generateEmbedding(
                    providerSetting = target.providerSetting,
                    params = EmbeddingGenerationParams(
                        model = target.model,
                        input = batch,
                        suppressContentLogs = true,
                    ),
                ).embeddings.also { require(it.size == batch.size) }
            }
            rankEmbeddedTools(candidateDocuments, embeddings, limit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Semantic search unavailable (${error.javaClass.simpleName})")
            null
        }
    }

    private fun embeddingText(document: ToolSearchDocument): String = listOf(
        document.toolName,
        document.serverName,
        document.description.take(360),
        document.paramKeyTokens.take(240),
    ).filter(String::isNotBlank).joinToString("\n")
}

internal fun rankEmbeddedTools(
    documents: List<ToolSearchDocument>,
    embeddings: List<List<Float>>,
    limit: Int,
): List<ToolSearchMatch>? {
    if (embeddings.size != documents.size + 1) return null
    val query = embeddings.first()
    val queryNorm = vectorNorm(query) ?: return null
    val scores = documents.mapIndexed { index, document ->
        val vector = embeddings[index + 1]
        if (vector.size != query.size) return null
        val norm = vectorNorm(vector) ?: return null
        val dot = query.indices.sumOf { query[it].toDouble() * vector[it] }
        document to (dot / (queryNorm * norm))
    }
    return scores.asSequence()
        .filter { (_, score) -> score > 0 }
        .sortedByDescending { (_, score) -> score }
        .take(limit)
        .mapIndexed { index, (document, _) -> ToolSearchMatch(document, rank = index, usedFallback = false) }
        .toList()
}

private fun vectorNorm(vector: List<Float>): Double? {
    if (vector.any { !it.isFinite() }) return null
    return sqrt(vector.sumOf { it.toDouble() * it }).takeIf { it > 0 }
}
