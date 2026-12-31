package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.providers.positiveTokenLimit
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.util.json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

private const val CODEX_MODELS_CLIENT_VERSION = "0.166.0"
internal const val GPT_IMAGE_2_MODEL_ID = "gpt-image-2"

internal fun openAIModelsUrl(providerSetting: ProviderSetting.OpenAI): HttpUrl =
    "${providerSetting.baseUrl.trimEnd('/')}/models"
        .toHttpUrl()
        .newBuilder()
        .apply {
            if (providerSetting.authType == OpenAIAuthType.CHATGPT_SUBSCRIPTION) {
                addQueryParameter("client_version", CODEX_MODELS_CLIENT_VERSION)
            }
        }
        .build()

internal fun parseOpenAIModels(body: String, authType: OpenAIAuthType = OpenAIAuthType.API_KEY): List<Model> {
    val bodyJson = json.parseToJsonElement(body).jsonObject
    val data = bodyJson["data"]?.jsonArray
        ?: bodyJson["models"]?.jsonArray
        ?: return emptyList()

    val models = data.mapNotNull { modelJson ->
        val modelObj = modelJson.jsonObject
        if (modelObj["supported_in_api"]?.jsonPrimitive?.booleanOrNull == false) {
            return@mapNotNull null
        }
        if (modelObj["visibility"]?.jsonPrimitive?.contentOrNull == "hide") {
            return@mapNotNull null
        }
        val id = modelObj["id"]?.jsonPrimitive?.contentOrNull
            ?: modelObj["slug"]?.jsonPrimitive?.contentOrNull
            ?: modelObj["model"]?.jsonPrimitive?.contentOrNull
            ?: return@mapNotNull null
        val displayName = modelObj["display_name"]?.jsonPrimitive?.contentOrNull ?: id
        val type = when {
            ModelRegistry.isTextEmbeddingModel(id) -> ModelType.EMBEDDING
            ModelRegistry.isOpenAIImageGenerationModel(id) -> ModelType.IMAGE
            else -> ModelType.CHAT
        }
        val topProvider = modelObj["top_provider"] as? JsonObject
        val contextLength = modelObj.positiveTokenLimit(
            "context_length", "max_context_length", "context_window", "input_token_limit", "max_input_tokens"
        ) ?: topProvider?.positiveTokenLimit("context_length", "context_window")
        val architecture = modelObj["architecture"] as? JsonObject
        val modalities = (modelObj["input_modalities"] ?: architecture?.get("input_modalities")) as? JsonArray
        val vision = (modelObj["supports_vision"] as? JsonPrimitive)?.booleanOrNull
            ?: modalities?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.takeIf { it.isNotEmpty() }?.any { it.equals("image", ignoreCase = true) }
        // A partial modality list may omit audio. Only an explicit flag can disable a registry default.
        val audio = (modelObj["supports_audio"] as? JsonPrimitive)?.booleanOrNull
            ?: modalities?.any { (it as? JsonPrimitive)?.contentOrNull.equals("audio", ignoreCase = true) }
                ?.takeIf { it }
        val reasoning = (modelObj["supports_reasoning"] as? JsonPrimitive)?.booleanOrNull
            ?: (modelObj["supported_reasoning_levels"] as? JsonArray)?.isNotEmpty()
        val defaults = ModelRegistry.MODEL_ABILITIES.getData(id)
        val registryInputs = ModelRegistry.MODEL_INPUT_MODALITIES.getData(id)
        val resolvedInputs = buildList {
            add(Modality.TEXT)
            if (vision == true || (vision == null && Modality.IMAGE in registryInputs)) add(Modality.IMAGE)
            if (audio == true || (audio == null && Modality.AUDIO in registryInputs)) add(Modality.AUDIO)
        }
        Model(
            modelId = id,
            displayName = displayName,
            contextLength = contextLength,
            contextLengthFromApi = contextLength != null,
            type = type,
            visionFromApi = vision,
            reasoningFromApi = reasoning,
            audioFromCatalog = audio,
            inputModalities = resolvedInputs,
            abilities = when (reasoning) {
                true -> if (ModelAbility.REASONING in defaults) defaults else defaults + ModelAbility.REASONING
                false -> defaults - ModelAbility.REASONING
                null -> defaults
            },
            outputModalities = if (type == ModelType.IMAGE) listOf(Modality.IMAGE) else listOf(Modality.TEXT),
        )
    }
    if (authType != OpenAIAuthType.CHATGPT_SUBSCRIPTION) return models

    // Codex uses the standalone Images endpoint independently of its chat model catalog.
    return models.filterNot { it.modelId == GPT_IMAGE_2_MODEL_ID } + Model(
        modelId = GPT_IMAGE_2_MODEL_ID,
        displayName = "GPT Image 2",
        type = ModelType.IMAGE,
        outputModalities = listOf(Modality.IMAGE),
    )
}
