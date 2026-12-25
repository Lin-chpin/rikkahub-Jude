package me.rerere.rikkahub.data.ai

import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.ImageReferenceUnsupportedException
import me.rerere.ai.provider.GoogleAuthType
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.bailianReferenceLimit
import me.rerere.ai.ui.ImageGenerationResult
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.ImageReferenceConfig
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

internal data class ImageGenerationExecution(
    val result: ImageGenerationResult,
    val referenceSubjectsUsed: Set<ImageReferenceSubject>,
    val endpoint: String,
    val warning: String? = null,
    val referenceSkippedReason: String? = null,
)

internal const val IMAGE_REFERENCE_SKIPPED_NO_FACE_OR_POV = "no_face_or_pov"

internal data class ImageReferencePromptGuard(
    val referenceSubjects: Set<ImageReferenceSubject>,
    val skippedReason: String? = null,
)

private val explicitNoFacePrompt = Regex(
    """(?ix)
        \bno\s+(?:visible|shown)\s+faces?\b(?!\s+(?:in|on)\s+(?:the\s+)?background\b)
        | \bno\s+faces?\s+(?:are\s+)?(?:visible|shown|in\s+frame)\b(?!\s+(?:in|on)\s+(?:the\s+)?background\b)
        | \bface\s+(?:is\s+)?not\s+visible\b
        | \bface\s+(?:is\s+)?not\s+shown\b
        | \bface\s+(?:is\s+)?not\s+in\s+frame\b
        | \bwithout\s+(?:showing\s+)?(?:(?:any|a|my|your|his|her|their|the)\s+)?face\b
        | \b(?:do\s+not|don't|dont|never)\s+(?:show|display|reveal|include|depict)\s+(?:(?:my|your|his|her|their|the)\s+)?face\b
        | \bnot\s+showing\s+(?:the\s+)?face\b
        | \bface\s+(?:is\s+)?(?:covered|obscured|hidden|blocked)\b
        | \b(?:covered|obscured|hidden|blocked)\s+face\b
        | \bphone\b.{0,40}\b(?:cover(?:ing|s)?|hide|hiding|block(?:ing|s)?)\b.{0,24}\bface\b
        | \barm\b.{0,50}\bacross\b.{0,30}\b(?:his|her|their|the)\s+eyes\b
        | \b(?:hands?|feet|arms?|legs?|collarbone)\s+only\b
        | \b(?:close[- ]up|detail shot|cropped? to)\b.{0,30}\b(?:hands?|feet|arms?|legs?|collarbone|back)\b
        | \bback view\b
        | 不露脸|不要露脸|别露脸|不拍脸|不要拍脸|别拍脸|不拍面部|不出现脸|脸部不可见|面部不可见|看不到脸|脸被遮挡|脸被手机遮住|脸被手臂遮住|遮脸|遮住脸|遮挡脸|挡住脸|背影
        | (?:只|仅)(?:拍|展示|显示|呈现)(?:到)?(?:手|手部|锁骨|背影|脚|脚部|腿|胳膊)(?:部)?(?:特写|近景)?
        | (?:手部|锁骨|背影|脚部|腿部)(?:特写|近景|局部)
    """.trimIndent(),
)
private val firstPersonLocalViewPrompt = Regex(
    """(?ix)
        \bfirst[- ]person(?:\s+(?:perspective|view|point\s+of\s+view|shot))?\b
        | \bpov\b.{0,50}\b(?:look(?:ing)?\s+down|downward\s+view)\b
        | 第一人称(?:视角|角度)?|第一视角|主观视角|\bPOV\b.{0,20}(?:低头|俯视|向下看|看向下方)|低头看
    """.trimIndent(),
)
private val explicitVisibleFacePrompt = Regex(
    """(?ix)
        \b(?:face|facial features)\b.{0,35}\b(?:clearly\s+)?(?:visible|shown|in frame)\b
        | \b(?:show(?:ing)?|visible)\s+(?:the\s+)?face\b
        | \bfront[- ]facing\b.{0,30}\b(?:face|portrait|selfie)\b
        | 露脸|露出.{0,6}(?:脸|面部)|正脸|(?:脸|面部)部?(?:特征)?清晰可见|脸部清楚可见
    """.trimIndent(),
)
private val explicitAssistantAppearancePrompt = Regex(
    """(?ix)
        \bassistant\b.{0,45}\b(?:
            (?:is\s+)?(?:clearly\s+)?(?:visible|shown)\s+in\s+(?:the\s+)?(?:frame|photo|picture|image|shot)
            | (?:is\s+)?in\s+(?:the\s+)?(?:frame|photo|picture|image|shot)
            | appears?\s+(?:in\s+(?:the\s+)?(?:frame|photo|picture|image|shot))?
            | (?:is\s+)?(?:standing|sitting|posing)
            | (?:is\s+)?seen\s+from\s+behind
        )\b
        | \bassistant['’]s\s+(?:human\s+form|body|upper\s+body|silhouette)\b.{0,20}\b(?:visible|shown|in\s+(?:the\s+)?(?:frame|photo|picture|image|shot))\b
        | \b(?:mirror\s+)?selfie\b.{0,20}\b(?:of|with)\s+(?:the\s+)?assistant\b
        | \bassistant\b.{0,20}\b(?:mirror\s+)?selfie\b
        | 助手.{0,20}(?:入镜|在画面中|出现在画面|站在|坐在|身体入镜|上半身入镜|背影入镜)
    """.trimIndent(),
)
private val explicitAssistantAbsencePrompt = Regex(
    """(?ix)
        \bno\s+assistant\b.{0,32}\b(?:in\s+(?:the\s+)?(?:frame|photo|picture|image|shot)|appears?|shown|visible)\b
        | \bassistant\b.{0,32}\b(?:does\s+not|doesn't|never)\s+(?:appear|show\s+up|feature)\b
        | \bassistant\b.{0,32}\b(?:
            not\s+(?:in\s+(?:the\s+)?(?:frame|photo|picture|image|shot)|visible\s+in\s+(?:the\s+)?(?:frame|photo|picture|image|shot)|present|shown\s+at\s+all)
            | outside\s+(?:the\s+)?(?:frame|photo|picture|image|shot)
        )\b
        | 助手.{0,20}(?:没有入镜|没有出现在画面|画面中没有|不在画面|不入镜|未入镜|不要入镜|别入镜|不在镜头|不出现)
    """.trimIndent(),
)

internal fun guardImageReferenceSubjects(
    prompt: String,
    requestedSubjects: Set<ImageReferenceSubject>,
): ImageReferencePromptGuard {
    val isExplicitlyNoFace = explicitNoFacePrompt.containsMatchIn(prompt)
    val isAmbiguousFirstPersonView = firstPersonLocalViewPrompt.containsMatchIn(prompt) &&
        !explicitVisibleFacePrompt.containsMatchIn(prompt)
    if (!isExplicitlyNoFace && !isAmbiguousFirstPersonView) {
        return ImageReferencePromptGuard(requestedSubjects)
    }

    // A requested reference identifies whose image to use, not whether they appear in this image.
    val assistantIsInFrame = explicitAssistantAppearancePrompt.containsMatchIn(prompt) &&
        !explicitAssistantAbsencePrompt.containsMatchIn(prompt)
    val subjectsToKeep = requestedSubjects.filterTo(mutableSetOf()) {
        it == ImageReferenceSubject.ASSISTANT && assistantIsInFrame
    }
    return if (subjectsToKeep.isNotEmpty()) {
        ImageReferencePromptGuard(referenceSubjects = subjectsToKeep)
    } else {
        ImageReferencePromptGuard(
            referenceSubjects = emptySet(),
            skippedReason = IMAGE_REFERENCE_SKIPPED_NO_FACE_OR_POV,
        )
    }
}

internal data class ImageGenerationRequestPlan(
    val endpoint: String,
    val params: ImageGenerationParams,
    val referenceSubjectsUsed: Set<ImageReferenceSubject>,
    val referenceCount: Int,
    val warning: String?,
    val referenceSkippedReason: String?,
)

internal fun createImageGenerationRequestPlan(
    target: ImageGenerationTarget,
    params: ImageGenerationParams,
    settings: Settings,
    guardedSubjects: ImageReferencePromptGuard,
    resolvedReference: ResolvedImageReference?,
): ImageGenerationRequestPlan {
    val reference = resolvedReference.takeIf { guardedSubjects.skippedReason == null }
    val identityPaths = reference?.paths.orEmpty()
    val allPaths = identityPaths + params.referenceImages
    val requestParams = if (allPaths.isEmpty()) params else params.copy(
        prompt = buildList {
            reference?.promptPrefix?.let(::add)
            if (params.referenceImages.isNotEmpty()) {
                val firstChatImage = identityPaths.size + 1
                val lastChatImage = allPaths.size
                val chatImageLabels = if (firstChatImage == lastChatImage) {
                    "Reference image $firstChatImage is a source image from this chat."
                } else {
                    "Reference images $firstChatImage to $lastChatImage are source images from this chat, in the order requested."
                }
                add("$chatImageLabels Use them to make the requested edits or to guide the requested visual elements.")
            }
            add(params.prompt)
        }.joinToString("\n\n"),
        referenceImages = allPaths,
    )
    val warning = imageReferenceWarning(
        requestedSubjects = guardedSubjects.referenceSubjects,
        config = settings.imageReferenceConfig,
        resolvedReference = reference,
    )
    return ImageGenerationRequestPlan(
        endpoint = imageGenerationEndpoint(target, hasReferences = allPaths.isNotEmpty()),
        params = requestParams,
        referenceSubjectsUsed = reference?.subjects.orEmpty(),
        referenceCount = allPaths.size,
        warning = warning,
        referenceSkippedReason = guardedSubjects.skippedReason,
    )
}

internal class ImageGenerationRequestException(
    val endpoint: String,
    val referenceSubjectsUsed: Set<ImageReferenceSubject>,
    val warning: String?,
    cause: Throwable,
    val referenceSkippedReason: String? = null,
) : IllegalStateException("Image generation request failed.", cause)

internal suspend fun <T> executeImageGenerationRequest(
    endpoint: String,
    referenceSubjectsUsed: Set<ImageReferenceSubject>,
    warning: String?,
    referenceSkippedReason: String? = null,
    request: suspend () -> T,
): T = try {
    request()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    throw ImageGenerationRequestException(
        endpoint,
        referenceSubjectsUsed,
        warning,
        error,
        referenceSkippedReason,
    )
}

internal fun imageReferenceWarning(
    requestedSubjects: Set<ImageReferenceSubject>,
    config: ImageReferenceConfig,
    resolvedReference: ResolvedImageReference?,
): String? {
    if (requestedSubjects.isEmpty()) return null
    if (!config.enabled) return "生图参考总开关已关闭，本次未附带身份参考图。"

    val usedSubjects = resolvedReference?.subjects.orEmpty()
    val missingSubjects = requestedSubjects - usedSubjects
    if (missingSubjects.isEmpty()) return null
    if (usedSubjects.isEmpty()) return "当前助手未配置生图参考图，本次未启用锁脸。"

    val used = usedSubjects.joinToString { it.name.lowercase() }
    return "部分主体没有已启用的参考图；实际附带：$used。"
}

internal const val IMAGE_REFERENCE_UNAVAILABLE =
    "生图参考图已不可用，请在生图参考设置中重新选择图片。"

internal class ImageReferenceUnavailableException : IllegalStateException(IMAGE_REFERENCE_UNAVAILABLE)

internal const val IMAGE_MODEL_REQUIRED =
    "仅支持使用专门的生图模型，不支持使用聊天模型生图。请前往「设置 → 模型 → 生图模型」选择专门的生图模型或配置独立生图 API。"

private const val IMAGE_GENERATION_LOG_TAG = "ImageGenerationService"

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

internal fun unsupportedImageReferenceModelName(target: ImageGenerationTarget): String? {
    val modelId = target.model.modelId.substringAfterLast('/').lowercase()
    val supportsReferenceImages = when (val provider = target.providerSetting) {
        is ProviderSetting.Google -> modelId.startsWith("gemini-")
        is ProviderSetting.OpenAI -> modelId != "dall-e-3" && !modelId.startsWith("dall-e-3-")
        is ProviderSetting.Claude -> false
    }
    return target.model.displayName.takeUnless { supportsReferenceImages }
}

internal fun unsupportedImageReferenceModelName(settings: Settings): String? =
    runCatching { resolveImageGenerationTarget(settings) }
        .getOrNull()
        ?.let(::unsupportedImageReferenceModelName)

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
    ): ImageGenerationExecution {
        if (target.model.type != ModelType.IMAGE || params.model.type != ModelType.IMAGE) {
            throw ImageGenerationUnavailableException(IMAGE_MODEL_REQUIRED)
        }
        val guardedSubjects = guardImageReferenceSubjects(params.prompt, referenceSubjects)
        val reference = if (guardedSubjects.skippedReason == null) {
            resolveReferences(settings, assistant, guardedSubjects.referenceSubjects)
        } else {
            null
        }
        val plan = createImageGenerationRequestPlan(
            target = target,
            params = params,
            settings = settings,
            guardedSubjects = guardedSubjects,
            resolvedReference = reference,
        )
        val unsupportedModelName = if (plan.referenceCount > 0) unsupportedImageReferenceModelName(target) else null
        if (unsupportedModelName != null) {
            throw ImageReferenceUnsupportedException(
                message = "所选生图模型 $unsupportedModelName 不支持参考图，请切换到支持图生图或编辑的 GPT Image 或 Gemini 原生生图模型。",
            )
        }
        val referenceDimensions = if (plan.referenceCount == 0) "[]" else imageReferenceDimensionSummary(plan.params.referenceImages)
        runCatching {
            Log.i(
                IMAGE_GENERATION_LOG_TAG,
                "request endpoint=${plan.endpoint} referenceCount=${plan.referenceCount} referenceDimensions=$referenceDimensions",
            )
        }
        val result = executeImageGenerationRequest(
            endpoint = plan.endpoint,
            referenceSubjectsUsed = plan.referenceSubjectsUsed,
            warning = plan.warning,
            referenceSkippedReason = plan.referenceSkippedReason,
        ) {
            providerManager.getProviderByType(target.providerSetting)
                .generateImage(target.providerSetting, plan.params)
        }
        return ImageGenerationExecution(
            result = result,
            referenceSubjectsUsed = plan.referenceSubjectsUsed,
            endpoint = plan.endpoint,
            warning = plan.warning,
            referenceSkippedReason = plan.referenceSkippedReason,
        )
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
            if (target.providerSetting is ProviderSetting.OpenAI) {
                val limit = target.providerSetting.bailianReferenceLimit(target.model.modelId) ?: 16
                require(images.size <= limit) {
                    "手动选图与生图参考合计最多 $limit 张，请减少手动选图或关闭生图参考。"
                }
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

internal fun imageGenerationEndpoint(target: ImageGenerationTarget, hasReferences: Boolean): String =
    when (val provider = target.providerSetting) {
        is ProviderSetting.OpenAI -> if (hasReferences && provider.bailianReferenceLimit(target.model.modelId) == null) {
            "images/edits"
        } else {
            "images/generations"
        }
        is ProviderSetting.Google -> when {
            provider.authType == GoogleAuthType.GEMINI_SUBSCRIPTION -> "v1internal:generateContent"
            target.model.modelId.startsWith("gemini-", ignoreCase = true) -> "generateContent"
            else -> "predict"
        }
        is ProviderSetting.Claude -> "unsupported"
    }

private suspend fun imageReferenceDimensionSummary(paths: List<String>): String = withContext(Dispatchers.IO) {
    paths.joinToString(prefix = "[", postfix = "]") { path ->
        runCatching {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, options)
            if (options.outWidth > 0 && options.outHeight > 0) {
                "${options.outWidth}x${options.outHeight}"
            } else {
                "unknown"
            }
        }.getOrDefault("unknown")
    }
}
