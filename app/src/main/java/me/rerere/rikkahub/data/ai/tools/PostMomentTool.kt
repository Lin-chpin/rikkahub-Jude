package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ImageReferenceUnsupportedException
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ImageGenerationUnavailableException
import me.rerere.rikkahub.data.ai.ImageGenerationRequestException
import me.rerere.rikkahub.data.ai.ImageReferenceSubject
import me.rerere.rikkahub.data.ai.ImageReferenceUnavailableException
import me.rerere.rikkahub.data.ai.IMAGE_REFERENCE_UNAVAILABLE
import me.rerere.rikkahub.service.MomentsPostTarget
import kotlinx.coroutines.CancellationException
import kotlin.uuid.Uuid

internal data class MomentImageArtifact(
    val uri: String,
    val referenceSubjectsUsed: Set<ImageReferenceSubject>,
    val endpoint: String,
    val warning: String? = null,
)

internal fun postMomentTool(
    target: MomentsPostTarget,
    post: suspend (
        scopeId: Uuid,
        content: String,
        contextNote: String,
        imageUris: List<String>,
        imageDescription: String,
    ) -> Uuid,
    publish: (MomentsPostTarget) -> Unit,
    allowMomentImageGeneration: Boolean = false,
    generateImage: (suspend (prompt: String, referenceSubjects: Set<ImageReferenceSubject>) -> MomentImageArtifact)? = null,
    onImageGenerationFailure: suspend (reason: String) -> Unit = {},
): Tool {
    val canGenerateImage = allowMomentImageGeneration && generateImage != null
    return Tool(
        name = "post_moment",
        description = """
            Post a short Moments update from the assistant during chat.
            Use this only when there is a sentence the assistant wants the user to see later in Moments,
            not for every pleasant exchange. The visible content should feel like a natural social feed post.
            当对话中出现值得纪念、想表达情绪、分享生活感、或适合留作动态的一句话时，可以使用 post_moment 发布朋友圈，但不要频繁。
        """.trimIndent().replace("\n", " ") + if (canGenerateImage) {
            " You may publish a generated image with a caption in one post_moment call: provide content and image_prompt. " +
                "Each post supports at most ONE generated image, not a batch or gallery. " +
                "Omit image_prompt for a text-only post. If image generation fails, nothing is published; " +
                "do not silently retry as text-only, and tell the user the returned reason."
        } else {
            " Only text-only posts are available in this context."
        },
        systemPrompt = { _, _ ->
            if (canGenerateImage) {
                "For a nonempty image_prompt, set reference_subjects to every user and/or assistant shown, including portraits and group photos; use [] only when neither appears. If image generation fails, the Moment was not published: do not retry as text-only, and tell the user the returned reason."
            } else {
                "Post a text-only Moment."
            }
        },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("content", buildJsonObject {
                        put("type", "string")
                        put("description", "Required nonempty visible Moments text, 1 to 3 natural sentences. " +
                            "For an illustrated post, this is the caption accompanying the image, not the image-generation prompt.")
                    })
                    put("context_note", buildJsonObject {
                        put("type", "string")
                        put("description", "Hidden note explaining why this was posted and the emotional context; " +
                            "not shown as the post text or image caption.")
                    })
                    if (canGenerateImage) {
                        put("image_prompt", buildJsonObject {
                            put("type", "string")
                            put("description", "Optional detailed scene description to generate and attach exactly ONE image " +
                                "to this Moment together with content as its caption. This tool generates and attaches the image itself; " +
                                "do not pass an image URL, URI, array or multiple image requests. Omit or leave empty to publish text only. " +
                                "If generation fails, the entire Moment is not published; do not retry as text-only.")
                        })
                        put("reference_subjects", buildJsonObject {
                            put("type", "array")
                            put("items", buildJsonObject {
                                put("type", "string")
                                put("enum", buildJsonArray { add("user"); add("assistant") })
                            })
                            put("description", "Required when image_prompt is nonempty. List the depicted participants: " +
                                "include user and/or assistant whenever they appear, including portraits or a photo of both. " +
                                "Use only these identity keys, not names or image URLs; use [] when neither participant appears.")
                        })
                    }
                },
                required = listOf("content", "context_note")
            )
        },
        needsApproval = false,
        execute = { params ->
            val obj = params.jsonObject
            val content = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val contextNote = obj["context_note"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val imagePrompt = obj["image_prompt"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (content.isBlank()) {
                listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("success", false)
                            put("error", "content is required")
                        }.toString()
                    )
                )
            } else if (imagePrompt.isNotBlank() && !canGenerateImage) {
                failure("Image generation is unavailable in this context; the Moment was not published.")
            } else {
                var imageGenerationError: String? = null
                val image = if (imagePrompt.isNotBlank()) {
                    val generator = requireNotNull(generateImage)
                    val referenceSubjects = parseImageReferenceSubjects(
                        value = obj["reference_subjects"],
                        prompt = imagePrompt,
                    )
                    try {
                        generator(imagePrompt, referenceSubjects)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        imageGenerationError = momentImageFailureMessage(error)
                        null
                    }
                } else {
                    null
                }
                val failureReason = imageGenerationError
                if (failureReason != null) {
                    onImageGenerationFailure(failureReason)
                    failure(failureReason)
                } else {
                    val momentId = post(
                        target.scopeId,
                        content,
                        contextNote,
                        image?.let { listOf(it.uri) }.orEmpty(),
                        imagePrompt.takeIf { image != null }.orEmpty(),
                    )
                    publish(target)
                    listOf(
                        UIMessagePart.Text(
                            buildJsonObject {
                                put("success", true)
                                put("moment_id", momentId.toString())
                                image?.let {
                                    put("reference_subjects_used", buildJsonArray {
                                        it.referenceSubjectsUsed.sortedBy { subject -> subject.name }
                                            .forEach { subject -> add(subject.name.lowercase()) }
                                    })
                                    put("endpoint", it.endpoint)
                                    it.warning?.let { warning -> put("warning", warning) }
                                }
                            }.toString()
                        )
                    )
                }
            }
        }
    )
}

private fun failure(message: String) = listOf(
    UIMessagePart.Text(
        buildJsonObject {
            put("success", false)
            put("error", message)
            put("published", false)
        }.toString()
    )
)

private fun momentImageFailureMessage(error: Exception): String = when (error) {
    is ImageGenerationUnavailableException -> error.message ?: "Image generation is unavailable."
    is ImageGenerationRequestException -> "Image generation request failed; the Moment was not published."
    is ImageReferenceUnavailableException -> IMAGE_REFERENCE_UNAVAILABLE
    is ImageReferenceUnsupportedException -> error.message ?: "The selected image model cannot use identity reference images."
    else -> "Image generation failed; the Moment was not published."
}
