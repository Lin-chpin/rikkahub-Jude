package me.rerere.ai.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid
import me.rerere.ai.registry.ModelRegistry

@Serializable
data class Model(
    val modelId: String = "",
    val displayName: String = "",
    val id: Uuid = Uuid.random(),
    val type: ModelType = ModelType.CHAT,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val inputModalities: List<Modality> = listOf(Modality.TEXT),
    val outputModalities: List<Modality> = listOf(Modality.TEXT),
    val abilities: List<ModelAbility> = emptyList(),
    val tools: Set<BuiltInTools> = emptySet(),
    val providerOverwrite: ProviderSetting? = null,
    val contextLength: Int? = null,
    val contextLengthFallbackConfirmed: Boolean = false,
    // API metadata may refresh; a manual override must survive model-list refreshes.
    val contextLengthFromApi: Boolean = false,
    // An omitted capability must not be mistaken for an explicit denial during sync.
    val visionFromApi: Boolean? = null,
    val reasoningFromApi: Boolean? = null,
    // The settings editor stores explicit user choices under this legacy key.
    val audioFromApi: Boolean? = null,
    val audioFromCatalog: Boolean? = null,
)

fun Model.supportsReasoning(): Boolean = reasoningFromApi ?: (
    ModelAbility.REASONING in abilities || ModelAbility.REASONING in ModelRegistry.MODEL_ABILITIES.getData(modelId)
)

fun Model.supportsAudioInput(): Boolean = audioFromApi ?: audioFromCatalog ?: (
    Modality.AUDIO in inputModalities || Modality.AUDIO in ModelRegistry.MODEL_INPUT_MODALITIES.getData(modelId)
)

@Serializable
enum class ModelType {
    CHAT,
    IMAGE,
    EMBEDDING,
}

@Serializable
enum class Modality {
    TEXT,
    IMAGE,
    AUDIO,
}

@Serializable
enum class ModelAbility {
    TOOL,
    REASONING,
}

// 模型(提供商)提供的内置工具选项
@Serializable
sealed class BuiltInTools {
    // https://ai.google.dev/gemini-api/docs/google-search?hl=zh-cn
    @Serializable
    @SerialName("search")
    data object Search : BuiltInTools()

    // https://ai.google.dev/gemini-api/docs/url-context?hl=zh-cn
    @Serializable
    @SerialName("url_context")
    data object UrlContext : BuiltInTools()

    @Serializable
    @SerialName("image_generation")
    data object ImageGeneration : BuiltInTools()
}



