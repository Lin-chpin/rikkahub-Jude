package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.datastore.Settings

internal fun Settings.withCompressionContextLength(
    chatModel: Model?,
    targetKey: String,
    contextLength: Int?,
    fallbackConfirmed: Boolean,
): Settings {
    // A dialog opened before a model switch must never write its window onto the new model.
    val compressionTargetKey = resolveCompressionContextBudget(this, chatModel).targetKey
    val repairsChatModel = chatModel != null && targetKey == "model:${chatModel.id}"
    if (compressionTargetKey != targetKey && !repairsChatModel) {
        throw CancellationException("Compression model changed")
    }
    require(contextLength == null || contextLength >= 4_000)
    val independent = !repairsChatModel && compressOpenAIConfig.enabled && compressOpenAIConfig.modelId.isNotBlank()
    if (independent) return copy(compressOpenAIConfig = compressOpenAIConfig.copy(
        contextLength = contextLength,
        contextLengthFallbackConfirmed = fallbackConfirmed,
        contextLengthFromApi = false,
    ))
    val model = (if (repairsChatModel) chatModel else resolveCompressionModel(this, chatModel))
        ?: throw CancellationException("Compression model unavailable")
    return copy(providers = providers.map { provider ->
        provider.copyProvider(models = provider.models.map { saved ->
            if (saved.id == model.id) saved.copy(
                contextLength = contextLength,
                contextLengthFallbackConfirmed = fallbackConfirmed,
                contextLengthFromApi = false,
            ) else saved
        })
    })
}
