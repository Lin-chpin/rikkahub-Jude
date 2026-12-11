package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.Model

internal fun Model.withFetchedContextLength(fetched: Model): Model {
    if (modelId != fetched.modelId || (contextLength?.let { it > 0 } == true && !contextLengthFromApi)) return this
    val window = fetched.contextLength?.takeIf { it > 0 } ?: return this
    return copy(contextLength = window, contextLengthFromApi = true)
}

internal fun CompressOpenAIConfig.withSelectedModelContext(model: Model): CompressOpenAIConfig {
    val sameModel = modelId.trim() == model.modelId.trim()
    if (sameModel && contextLength?.let { it > 0 } == true && !contextLengthFromApi) return this
    val window = model.contextLength?.takeIf { it > 0 }
    return copy(
        modelId = model.modelId,
        contextLength = window ?: contextLength?.takeIf { sameModel },
        contextLengthFromApi = window != null || (sameModel && contextLengthFromApi),
        contextLengthFallbackConfirmed = sameModel && contextLengthFallbackConfirmed,
    )
}
