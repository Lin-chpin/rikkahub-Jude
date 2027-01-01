package me.rerere.rikkahub.data.ai.tools

import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.ImageReferenceUnsupportedException
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ImageGenerationExecution
import me.rerere.rikkahub.data.ai.ImageGenerationRequestException
import me.rerere.rikkahub.data.ai.ImageGenerationService
import me.rerere.rikkahub.data.ai.ImageGenerationTarget
import me.rerere.rikkahub.data.ai.ImageGenerationUnavailableException
import me.rerere.rikkahub.data.ai.ImageReferenceSubject
import me.rerere.rikkahub.data.ai.ImageReferenceUnavailableException
import me.rerere.rikkahub.data.ai.guardImageReferenceSubjects
import me.rerere.rikkahub.data.ai.resolveImageGenerationTarget
import me.rerere.rikkahub.data.ai.ToolExecutionException
import me.rerere.rikkahub.data.ai.appendRateLimitHint
import me.rerere.rikkahub.data.ai.extractRateLimitFailureInfo
import me.rerere.rikkahub.data.ai.formatRateLimitRetryHint
import me.rerere.rikkahub.data.images.ChatPhotoAspectRatioCache
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.LocalAlbumImageSource
import me.rerere.rikkahub.data.files.resolveLocalAlbumImageSource
import me.rerere.rikkahub.data.model.Assistant
import java.io.File
import java.io.IOException
import java.util.Base64

internal const val IMAGE_GENERATION_TOOL_NAME = "generate_image"
internal const val MAX_IMAGE_GENERATION_SLOTS = 4
private const val MAX_CHAT_IMAGE_REFERENCES = 3
internal const val CHAT_IMAGE_REFERENCE_MISSING = "chat_image_reference_missing"
private const val ASSISTANT_IMAGE_REFERENCE_RULE =
    "Whenever the image shows the assistant's human form (even if the face is partially turned, partially obscured, or a mirror selfie), reference_subjects MUST include [\"assistant\"] to maintain visual identity and hair consistency."
private const val CHAT_IMAGE_REFERENCE_RULE =
    "When the user asks to edit an image in the current context, replace its background, change its style, or use it as a clothing or composition reference, set source_image_indices for that slot. Count only uncompressed chat images from newest to oldest, including user uploads and generated images: 1 is the newest, 2 is the second newest. Images mentioned only in a summary are unavailable. Use at most 3 images in the order you want them attached. Omit the field or use [] for no chat images. You can combine this field with reference_subjects when identity references are needed."

internal class ChatImageReferenceMissingException(index: Int) :
    IllegalStateException("找不到聊天里的第 ${index} 张参考图，请重新选择或发送原图。")

internal data class ImageGenerationSlot(
    val prompt: String,
    val aspectRatio: ImageAspectRatio,
    val referenceSubjects: Set<ImageReferenceSubject>,
    val referenceSkippedReason: String? = null,
    val sourceImageIndices: List<Int> = emptyList(),
)

internal data class ImageGenerationSlotCallResult<T>(
    val index: Int,
    val value: T? = null,
    val error: Exception? = null,
)

internal data class StoredImageGenerationSlot(
    val index: Int,
    val execution: ImageGenerationExecution?,
    val image: UIMessagePart.Image?,
    val error: Exception?,
    val requestedReferenceSkippedReason: String? = null,
) {
    val succeeded: Boolean get() = image != null
    private val requestFailure: ImageGenerationRequestException?
        get() = error as? ImageGenerationRequestException
    val referenceSubjectsUsed: Set<ImageReferenceSubject>
        get() = execution?.referenceSubjectsUsed ?: requestFailure?.referenceSubjectsUsed.orEmpty()
    val endpoint: String
        get() = execution?.endpoint ?: requestFailure?.endpoint ?: "not_sent"
    val warning: String?
        get() = execution?.warning ?: requestFailure?.warning
    val referenceSkippedReason: String?
        get() = execution?.referenceSkippedReason
            ?: requestFailure?.referenceSkippedReason
            ?: requestedReferenceSkippedReason
    val errorCode: String?
        get() = when {
            error == null -> null
            requestFailure != null -> "image_generation_request_failed"
            execution != null -> "image_generation_image_save_failed"
            error is ChatImageReferenceMissingException -> CHAT_IMAGE_REFERENCE_MISSING
            error is ImageReferenceUnavailableException -> "image_reference_missing"
            error is ImageReferenceUnsupportedException -> "image_reference_unsupported"
            error is ImageGenerationUnavailableException -> "image_generation_unavailable"
            else -> "image_generation_slot_failed"
        }
    val rateLimitTiming get() = error?.extractRateLimitFailureInfo()?.takeIf { it.hasTiming }
    val safeErrorMessage: String?
        get() = when (errorCode) {
            null -> null
            "image_generation_request_failed" -> appendRateLimitHint(
                "生图请求失败。",
                rateLimitTiming?.let { formatRateLimitRetryHint(it.retryAfterSeconds, it.quotaResetAt) },
            )
            "image_generation_image_save_failed" -> "图片已生成，但保存失败。"
            CHAT_IMAGE_REFERENCE_MISSING -> error?.message
            "image_reference_missing" -> "生图参考图不可用。"
            "image_reference_unsupported" -> "所选生图模型不支持参考图。"
            "image_generation_unavailable" -> "生图服务未配置或不可用。"
            else -> "该槽位生成失败。"
        }
}

internal fun StoredImageGenerationSlot.toSummaryJson(): JsonObject = buildJsonObject {
    put("index", index + 1)
    put("success", succeeded)
    put("reference_subjects_used", buildJsonArray {
        referenceSubjectsUsed.sortedBy { it.name }.forEach { add(it.name.lowercase()) }
    })
    put("reference_skipped_reason", referenceSkippedReason?.let(::JsonPrimitive) ?: JsonNull)
    put("endpoint", endpoint)
    put("warning", warning?.let(::JsonPrimitive) ?: JsonNull)
    put("error_code", errorCode?.let(::JsonPrimitive) ?: JsonNull)
    put("error", safeErrorMessage?.let(::JsonPrimitive) ?: JsonNull)
    rateLimitTiming?.retryAfterSeconds?.let { put("retry_after_seconds", it) }
    rateLimitTiming?.quotaResetAt?.let { put("quota_reset_at", it) }
}

internal fun imageGenerationToolParameters(): InputSchema.Obj {
    val imageSlot = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("prompt", buildJsonObject {
                put("type", "string")
                put("description", "Describe one standalone photo only. Never describe multiple images, panels, storyboards, or a collage in one slot.")
            })
            put("aspect_ratio", buildJsonObject {
                put("type", "string")
                put("enum", buildJsonArray {
                    add("square")
                    add("landscape")
                    add("portrait")
                })
                put("description", "Image shape: square, landscape, or portrait")
            })
            put("reference_subjects", buildJsonObject {
                put("type", "array")
                put("items", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add("assistant")
                        add("user")
                    })
                })
                put(
                    "description",
                    "Required. $ASSISTANT_IMAGE_REFERENCE_RULE Include user only when the user's face should be clearly visible. Use [] when no assistant appears and the user's face should not be clearly visible, such as first-person/object views, body-part-only views, covered user faces, landscapes, food, or still life.",
                )
            })
            put("source_image_indices", buildJsonObject {
                put("type", "array")
                put("maxItems", MAX_CHAT_IMAGE_REFERENCES)
                put("items", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                })
                put("description", CHAT_IMAGE_REFERENCE_RULE)
            })
        })
        put("required", buildJsonArray {
            add("prompt")
            add("reference_subjects")
        })
    }
    return InputSchema.Obj(
        properties = buildJsonObject {
            put("images", buildJsonObject {
                put("type", "array")
                put("minItems", 1)
                put("maxItems", MAX_IMAGE_GENERATION_SLOTS)
                put("items", imageSlot)
                put("description", "One slot per independent photo. Put every requested photo in this array in the desired order.")
            })
        },
        required = listOf("images"),
    )
}

internal fun parseImageGenerationSlots(arguments: JsonObject): List<ImageGenerationSlot> {
    if ("images" !in arguments) {
        val prompt = arguments["prompt"]?.asString()
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?: throw ToolExecutionException("argument_parsing", "invalid_arguments")
        return listOf(
            imageGenerationSlot(
                prompt = prompt,
                aspectRatio = parseImageAspectRatio(arguments["aspect_ratio"]),
                referenceSubjects = parseImageReferenceSubjects(arguments["reference_subjects"], prompt),
                sourceImageIndices = parseSourceImageIndices(arguments["source_image_indices"]),
            ),
        )
    }

    val images = arguments["images"] as? JsonArray
        ?: throw ToolExecutionException("argument_parsing", "invalid_arguments")
    if (images.size !in 1..MAX_IMAGE_GENERATION_SLOTS) {
        throw ToolExecutionException("argument_parsing", "invalid_arguments")
    }
    return images.map { element ->
        val image = element as? JsonObject
            ?: throw ToolExecutionException("argument_parsing", "invalid_arguments")
        val prompt = image["prompt"]?.asString()
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?: throw ToolExecutionException("argument_parsing", "invalid_arguments")
        val referenceSubjects = image["reference_subjects"] as? JsonArray
            ?: throw ToolExecutionException("argument_parsing", "invalid_arguments")
        imageGenerationSlot(
            prompt = prompt,
            aspectRatio = parseImageAspectRatio(image["aspect_ratio"]),
            referenceSubjects = parseImageReferenceSubjects(referenceSubjects, prompt),
            sourceImageIndices = parseSourceImageIndices(image["source_image_indices"]),
        )
    }
}

private fun imageGenerationSlot(
    prompt: String,
    aspectRatio: ImageAspectRatio,
    referenceSubjects: Set<ImageReferenceSubject>,
    sourceImageIndices: List<Int>,
): ImageGenerationSlot {
    val guardedSubjects = guardImageReferenceSubjects(prompt, referenceSubjects)
    return ImageGenerationSlot(
        prompt = prompt,
        aspectRatio = aspectRatio,
        referenceSubjects = guardedSubjects.referenceSubjects,
        referenceSkippedReason = guardedSubjects.skippedReason,
        sourceImageIndices = sourceImageIndices,
    )
}

private fun parseSourceImageIndices(element: JsonElement?): List<Int> {
    if (element == null) return emptyList()
    val indices = (element as? JsonArray)?.takeIf { it.size <= MAX_CHAT_IMAGE_REFERENCES }
        ?: throw ToolExecutionException("argument_parsing", "invalid_arguments")
    return indices.map {
        (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull
            ?: throw ToolExecutionException("argument_parsing", "invalid_arguments")
    }
}

internal fun resolveChatImagePaths(
    indices: List<Int>,
    imageUrls: List<String>,
    appFilesDir: File,
): List<String> {
    if (indices.isEmpty()) return emptyList()
    val attachmentDirs = listOf(FileFolders.UPLOAD, FileFolders.IMAGES).map {
        appFilesDir.resolve(it).canonicalFile
    }
    return indices.map { index ->
        val url = index.takeIf { it > 0 }?.let { imageUrls.getOrNull(it - 1) }
            ?: throw ChatImageReferenceMissingException(index)
        // Resolve each requested position before checking availability so missing files don't shift the indices.
        val source = resolveLocalAlbumImageSource(url) as? LocalAlbumImageSource.LocalFile
        val file = try {
            source?.file?.canonicalFile?.takeIf {
                it.parentFile in attachmentDirs && it.isFile && it.canRead() && it.length() > 0L
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        file?.absolutePath ?: throw ChatImageReferenceMissingException(index)
    }
}

internal fun ImageGenerationSlot.toParams(
    target: ImageGenerationTarget,
    chatImagePaths: List<String> = emptyList(),
): ImageGenerationParams =
    ImageGenerationParams(
        model = target.model,
        prompt = prompt,
        referenceImages = chatImagePaths,
        numOfImages = 1,
        aspectRatio = aspectRatio,
        customHeaders = target.model.customHeaders,
        customBody = target.model.customBodies + target.customBody,
    )

internal suspend fun <T, R> generateImageSlotsConcurrently(
    slots: List<T>,
    generate: suspend (index: Int, slot: T) -> R,
): List<ImageGenerationSlotCallResult<R>> = coroutineScope {
    slots.mapIndexed { index, slot ->
        async {
            try {
                ImageGenerationSlotCallResult(index = index, value = generate(index, slot))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ImageGenerationSlotCallResult(index = index, error = error)
            }
        }
    }.awaitAll()
}

internal fun ensureAnyImageSlotSucceeded(slots: List<StoredImageGenerationSlot>) {
    if (slots.any(StoredImageGenerationSlot::succeeded)) return

    val firstError = slots.firstOrNull { it.error is ChatImageReferenceMissingException }?.error
        ?: slots.firstNotNullOfOrNull(StoredImageGenerationSlot::error)
    when (firstError) {
        is ChatImageReferenceMissingException -> throw ToolExecutionException(
            "configuration",
            CHAT_IMAGE_REFERENCE_MISSING,
            firstError,
        )

        is ImageReferenceUnavailableException -> throw ToolExecutionException(
            "configuration",
            "image_reference_missing",
            firstError,
        )

        is ImageReferenceUnsupportedException -> throw ToolExecutionException(
            "configuration",
            "image_reference_unsupported",
            firstError,
        )

        is ImageGenerationUnavailableException -> throw ToolExecutionException(
            "configuration",
            "image_generation_unavailable",
            firstError,
        )

        else -> throw ToolExecutionException("execution", "image_generation_all_slots_failed", firstError)
    }
}

internal fun createImageGenerationTool(
    readSettings: suspend () -> Settings,
    assistant: Assistant,
    imageGenerationService: ImageGenerationService,
    filesManager: FilesManager,
    readChatImageUrls: () -> List<String> = { emptyList() },
): Tool = Tool(
    name = IMAGE_GENERATION_TOOL_NAME,
    description = "Generate or edit 1 to 4 independent photos in one call by filling one images slot per photo. Never combine multiple photos, panels, storyboards, or a collage in a single slot. $ASSISTANT_IMAGE_REFERENCE_RULE Include user only when the user's face should be clearly visible. For multiple photos, vary pose, head angle, expression, gaze, and framing unless the user requests a uniform set. $CHAT_IMAGE_REFERENCE_RULE",
    parameters = { imageGenerationToolParameters() },
    systemPrompt = { _, _ ->
        """
            When the user explicitly asks for N photos (1 to 4), call `$IMAGE_GENERATION_TOOL_NAME` once with N entries in `images`; do not split one request into multiple tool calls. Each entry must describe exactly one standalone photo. Never put multiple photos, panels, storyboards, a split screen, or a top/bottom collage into one slot. Set `reference_subjects` independently for every slot. $ASSISTANT_IMAGE_REFERENCE_RULE Include "user" only when the user's face should be clearly visible, such as a face-visible selfie, portrait, or group photo. Use [] when no assistant appears and the user's face should not be clearly visible, including first-person POV looking down at hands or objects; hand, collarbone, back, feet, or other body-part-only framing; a user face hidden or covered by a phone or arm; and landscapes, food, or still life. Those no-reference examples do not override the assistant rule when the assistant's human form appears. For multiple photos, vary pose, head angle, expression, gaze, and framing unless the user requests a uniform set. Do not reproduce the reference image's pose, expression, or framing unless requested. $CHAT_IMAGE_REFERENCE_RULE Do not call this tool to analyze or describe an existing image. If generation fails, tell the user clearly and do not claim an image was created.
        """.trimIndent()
    },
    execute = { arguments ->
        val args = arguments.asObject()
        val slots = parseImageGenerationSlots(args)
        try {
            val settings = readSettings()
            val target = resolveImageGenerationTarget(settings)
            val chatImageUrls = if (slots.any { it.sourceImageIndices.isNotEmpty() }) {
                readChatImageUrls()
            } else {
                emptyList()
            }
            val generatedSlots = generateImageSlotsConcurrently(slots) { _, slot ->
                val chatImagePaths = if (slot.sourceImageIndices.isEmpty()) emptyList() else withContext(Dispatchers.IO) {
                    resolveChatImagePaths(slot.sourceImageIndices, chatImageUrls, filesManager.appFilesDir)
                }
                imageGenerationService.generate(
                    target = target,
                    params = slot.toParams(target, chatImagePaths),
                    settings = settings,
                    assistant = assistant,
                    referenceSubjects = slot.referenceSubjects,
                )
            }
            val storedSlots = generatedSlots.map { generated ->
                val execution = generated.value
                if (execution == null) {
                    StoredImageGenerationSlot(
                        index = generated.index,
                        execution = null,
                        image = null,
                        error = generated.error,
                        requestedReferenceSkippedReason = slots[generated.index].referenceSkippedReason,
                    )
                } else {
                    try {
                        val item = execution.result.items.firstOrNull()
                            ?: error("生图服务没有返回图片。")
                        val rawBase64 = item.data.substringAfter("base64,", item.data)
                        val bytes = Base64.getDecoder().decode(rawBase64)
                        val mimeType = item.mimeType.takeIf(String::isNotBlank) ?: "image/png"
                        val extension = mimeType.substringAfter('/', "png")
                            .replace("jpeg", "jpg", ignoreCase = true)
                            .filter(Char::isLetterOrDigit)
                            .ifBlank { "png" }
                        val uri = filesManager.createGeneratedImageFilesByByteArrays(
                            byteArrays = listOf(bytes),
                            displayName = "generated_image.$extension",
                            mimeType = mimeType,
                        ).singleOrNull() ?: error("无法保存生成的图片。")
                        readImageDimensions(bytes)?.let { (width, height) ->
                            ChatPhotoAspectRatioCache.record(uri.toString(), width, height)
                        }
                        StoredImageGenerationSlot(
                            index = generated.index,
                            execution = execution,
                            image = UIMessagePart.Image(uri.toString()),
                            error = null,
                            requestedReferenceSkippedReason = slots[generated.index].referenceSkippedReason,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        StoredImageGenerationSlot(
                            index = generated.index,
                            execution = execution,
                            image = null,
                            error = error,
                            requestedReferenceSkippedReason = slots[generated.index].referenceSkippedReason,
                        )
                    }
                }
            }
            ensureAnyImageSlotSucceeded(storedSlots)

            val images = storedSlots.mapNotNull(StoredImageGenerationSlot::image)
            val slotWarnings = buildList {
                storedSlots.forEach { slot ->
                    slot.warning?.let { add("第 ${slot.index + 1} 张：$it") }
                    slot.error?.takeIf { !slot.succeeded }?.let {
                        add("第 ${slot.index + 1} 张生成失败：${slot.safeErrorMessage}")
                    }
                }
            }
            val endpoints = storedSlots.map(StoredImageGenerationSlot::endpoint)
                .filterNot { it == "not_sent" }
                .distinct()
            val usedSubjects = storedSlots.flatMapTo(mutableSetOf()) {
                it.referenceSubjectsUsed
            }
            val resultSummary = buildJsonObject {
                put("success", images.isNotEmpty())
                put("slots", buildJsonArray {
                    storedSlots.forEach { add(it.toSummaryJson()) }
                })
                put("reference_subjects_used", buildJsonArray {
                    usedSubjects.sortedBy { it.name }.forEach { add(it.name.lowercase()) }
                })
                put("endpoint", endpoints.singleOrNull() ?: if (endpoints.isEmpty()) "not_sent" else "multiple")
                slotWarnings.takeIf { it.isNotEmpty() }?.let { warnings ->
                    put("warning", warnings.joinToString("\n"))
                }
            }
            listOf(UIMessagePart.Text(resultSummary.toString())) + images
        } catch (error: ImageReferenceUnavailableException) {
            throw ToolExecutionException("configuration", "image_reference_missing", error)
        } catch (error: ImageReferenceUnsupportedException) {
            throw ToolExecutionException("configuration", "image_reference_unsupported", error)
        } catch (error: ImageGenerationUnavailableException) {
            throw ToolExecutionException("configuration", "image_generation_unavailable", error)
        }
    },
)
private fun JsonElement.asObject(): JsonObject = try {
    jsonObject
} catch (_: IllegalStateException) {
    throw ToolExecutionException("argument_parsing", "invalid_arguments")
}

private fun JsonElement.asString(): String? = (this as? JsonPrimitive)
    ?.takeIf(JsonPrimitive::isString)
    ?.contentOrNull

private fun parseImageAspectRatio(value: JsonElement?): ImageAspectRatio = when (value?.asString()) {
    null, "square" -> ImageAspectRatio.SQUARE
    "landscape" -> ImageAspectRatio.LANDSCAPE
    "portrait" -> ImageAspectRatio.PORTRAIT
    else -> throw ToolExecutionException("argument_parsing", "invalid_arguments")
}

internal fun parseImageReferenceSubjects(
    value: JsonElement?,
    prompt: String,
): Set<ImageReferenceSubject> = when (value) {
    null, JsonNull -> inferImageReferenceSubjects(prompt)
    is JsonArray -> value.mapTo(mutableSetOf()) { subject ->
        when ((subject as? JsonPrimitive)?.contentOrNull) {
            "user" -> ImageReferenceSubject.USER
            "assistant" -> ImageReferenceSubject.ASSISTANT
            else -> throw ToolExecutionException("argument_parsing", "invalid_arguments")
        }
    }
    else -> throw ToolExecutionException("argument_parsing", "invalid_arguments")
}

private fun inferImageReferenceSubjects(prompt: String): Set<ImageReferenceSubject> {
    val normalized = prompt.lowercase()
    val userCues = listOf(
        "用户本人", "画我", "画出我", "我的脸", "我的照片", "我本人", "我自己", "我和你", "我们俩", "咱俩",
    )
    val assistantCues = listOf(
        "助手本人", "画你", "画出你", "你的脸", "你的样子", "我和你", "我们俩", "咱俩",
    )
    val sharedIdentityCues = listOf("both of us", "me and you", "you and me", "us together", "we are together")
    val userEnglishCue = Regex("\\b(me|myself)\\b|\\bmy\\s+(face|portrait|photo|likeness)\\b|\\bself[- ]portrait\\b")
    val assistantEnglishCue = Regex(
        "\\b(yourself)\\b|\\byour\\s+(face|portrait|likeness)\\b|\\b(?:draw|depict|paint)\\s+you\\b|\\byou\\s+(?:standing|sitting|walking|wearing|in the scene)\\b|\\bwith\\s+you\\b"
    )
    val userExplicitlyExcluded = Regex(
        "\\b(?:(?:do\\s+not|don't|dont|never)\\s+(?:include|draw|show|depict|put)\\s+me|(?:keep|leave|exclude|remove)\\s+me\\s+(?:out|from))\\b|\\bwithout\\s+me\\b|\\bme\\s+out\\s+of\\b|\\bnot\\s+me\\b|(?:不要|别|不必|不用).{0,8}(?:把)?我.{0,8}(?:画|绘|放|加|带).{0,8}(?:进去|进来|上|入画)|(?:不画|别画|不要画|排除).{0,4}我"
    ).containsMatchIn(normalized)
    val userAppears = !userExplicitlyExcluded && (
        userCues.any(normalized::contains) ||
            userEnglishCue.containsMatchIn(normalized) || sharedIdentityCues.any(normalized::contains)
        )
    val assistantExplicitlyExcluded = Regex(
        "\\bnot\\s+with\\s+you\\b|\\bwithout\\s+you\\b|\\b(?:(?:do\\s+not|don't|dont|never)\\s+(?:include|draw|show|depict|put)\\s+you|(?:keep|leave|exclude|remove)\\s+you\\s+(?:out|from))\\b|(?:不要|别|不必|不用|不需要).{0,8}(?:把)?你.{0,8}(?:画|绘|放|加|带).{0,8}(?:进去|进来|上|入画)|(?:不画|别画|不要画|排除).{0,4}你"
    ).containsMatchIn(normalized)
    val assistantAppears = !assistantExplicitlyExcluded && (
        assistantCues.any(normalized::contains) ||
            assistantEnglishCue.containsMatchIn(normalized) || sharedIdentityCues.any(normalized::contains)
        )
    return buildSet {
        if (userAppears) add(ImageReferenceSubject.USER)
        if (assistantAppears) add(ImageReferenceSubject.ASSISTANT)
    }
}

private fun readImageDimensions(bytes: ByteArray): Pair<Int, Int>? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    return options.outWidth.takeIf { it > 0 }?.let { width ->
        options.outHeight.takeIf { it > 0 }?.let { height -> width to height }
    }
}
