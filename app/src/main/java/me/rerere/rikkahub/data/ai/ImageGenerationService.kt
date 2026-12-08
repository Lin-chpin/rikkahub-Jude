package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ImageGenerationResult
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant

internal data class ImageGenerationTarget(
    val providerSetting: ProviderSetting,
    val model: Model,
    val customBody: List<CustomBody> = emptyList(),
)

class ImageGenerationUnavailableException(message: String) : IllegalStateException(message)

internal const val IMAGE_REFERENCE_UNAVAILABLE =
    "生图参考图已不可用，请在生图参考设置中重新选择图片。"

internal class ImageReferenceUnavailableException : IllegalStateException(IMAGE_REFERENCE_UNAVAILABLE)

internal const val IMAGE_MODEL_REQUIRED =
    "仅支持使用专门的生图模型，不支持使用聊天模型生图。请前往「设置 → 模型 → 生图模型」选择专门的生图模型或配置独立生图 API。"

internal fun resolveImageGenerationTarget(settings: Settings): ImageGenerationTarget {
    val imageApi = settings.imageGenerationOpenAIConfig
    if (imageApi.enabled) {
        val modelId = imageApi.modelId.trim()
        if (modelId.isBlank()) {
            throw ImageGenerationUnavailableException("请在模型设置中填写生图 API 模型名称。")
        }
        val baseUrl = imageApi.baseUrl.trim().trimEnd('/')
        if (baseUrl.isBlank()) {
            throw ImageGenerationUnavailableException("请在模型设置中填写生图 API 地址。")
        }
        val model = Model(
            modelId = modelId,
            displayName = modelId,
            type = ModelType.IMAGE,
        )
        val size = imageApi.size.trim().ifBlank {
            if (modelId.equals("brain/januspro", ignoreCase = true)) "384x384" else ""
        }
        val customBody = size.takeIf(String::isNotBlank)?.let {
            listOf(CustomBody(key = "size", value = JsonPrimitive(it)))
        }.orEmpty()
        return ImageGenerationTarget(
            providerSetting = ProviderSetting.OpenAI(
                name = "Image generation API",
                apiKey = imageApi.apiKey,
                baseUrl = baseUrl,
            ),
            model = model,
            customBody = customBody,
        )
    }

    val model = settings.findModelById(settings.imageGenerationModelId)
        ?.takeIf { it.type == ModelType.IMAGE }
        ?: throw ImageGenerationUnavailableException(IMAGE_MODEL_REQUIRED)
    val providerSetting = model.findProvider(settings.providers)
        ?: throw ImageGenerationUnavailableException("所选生图模型的服务商不可用。")
    return ImageGenerationTarget(providerSetting = providerSetting, model = model)
}

class ImageGenerationService(
    private val providerManager: ProviderManager,
    private val filesManager: FilesManager,
) {
    internal suspend fun generate(
        target: ImageGenerationTarget,
        params: ImageGenerationParams,
        settings: Settings,
        assistant: Assistant,
        referenceSubjects: Set<ImageReferenceSubject>,
    ): ImageGenerationResult {
        if (target.model.type != ModelType.IMAGE || params.model.type != ModelType.IMAGE) {
            throw ImageGenerationUnavailableException(IMAGE_MODEL_REQUIRED)
        }
        val reference = resolveReferences(settings, assistant, referenceSubjects)
        val request = if (reference == null) params else params.copy(
            prompt = "${reference.promptPrefix}\n\n${params.prompt}",
            referenceImages = reference.paths,
        )
        return providerManager.getProviderByType(target.providerSetting)
            .generateImage(target.providerSetting, request)
    }

    internal suspend fun edit(
        target: ImageGenerationTarget,
        params: ImageEditParams,
        settings: Settings,
        assistant: Assistant,
    ): ImageGenerationResult {
        val reference = resolveReferences(settings, assistant, ImageReferenceSubject.entries.toSet())
        val provider = providerManager.getProviderByType(target.providerSetting)
        return if (reference == null) {
            provider.editImage(target.providerSetting, params)
        } else {
            val images = reference.paths + params.images
            require(target.providerSetting !is ProviderSetting.OpenAI || images.size <= 16) {
                "手动选图与生图参考合计最多 16 张，请减少手动选图或关闭生图参考。"
            }
            provider.generateImage(target.providerSetting, ImageGenerationParams(
                model = target.model,
                prompt = "${reference.promptPrefix}\n\n${params.prompt}",
                referenceImages = images,
                numOfImages = params.numOfImages,
                aspectRatio = params.aspectRatio,
                customHeaders = params.customHeaders,
                customBody = params.customBody,
            ))
        }
    }

    private suspend fun resolveReferences(
        settings: Settings,
        assistant: Assistant,
        subjects: Set<ImageReferenceSubject>,
    ): ResolvedImageReference? {
        val reference = resolveImageReference(
            config = settings.imageReferenceConfig,
            assistantId = assistant.id.toString(),
            assistantName = assistant.name,
            subjects = subjects,
        ) ?: return null
        return withContext(Dispatchers.IO) {
            reference.copy(paths = reference.paths.map { path ->
                filesManager.findImageReferencePath(path)
                    ?: throw ImageReferenceUnavailableException()
            })
        }
    }
}
