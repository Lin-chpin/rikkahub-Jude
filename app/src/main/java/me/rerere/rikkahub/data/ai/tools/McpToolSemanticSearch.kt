package me.rerere.rikkahub.data.ai.tools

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
import okio.ByteString.Companion.encodeUtf8
import kotlin.math.sqrt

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

internal class McpToolSemanticSearch private constructor() {
    internal companion object {
        suspend fun embed(
            provider: Provider<ProviderSetting.OpenAI>,
            target: McpToolSemanticTarget,
            inputs: List<String>,
        ): List<List<Float>> = inputs.chunked(EMBEDDING_BATCH_SIZE).flatMap { batch ->
            provider.generateEmbedding(
                providerSetting = target.providerSetting,
                params = EmbeddingGenerationParams(
                    model = target.model,
                    input = batch,
                    suppressContentLogs = true,
                ),
            ).embeddings.also { require(it.size == batch.size) }
        }

        fun McpToolSemanticTarget.cacheRouteKey(): String = listOf(
            providerSetting.baseUrl.trimEnd('/'),
            model.modelId,
            providerSetting.apiKey,
        ).joinToString("") { "${it.length}:$it" }.embeddingHash()
    }
}

internal fun vectorNorm(vector: List<Float>): Double? {
    if (vector.any { !it.isFinite() }) return null
    return sqrt(vector.sumOf { it.toDouble() * it }).takeIf { it > 0 }
}

internal class ToolEmbeddingInput(routeKey: String, documentId: String, val text: String) {
    val cacheKey = "$routeKey:$documentId".embeddingHash()
    val textHash = text.embeddingHash()
}

internal fun String.embeddingHash(): String = encodeUtf8().sha256().hex()
