package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.providers.openai.GPT_IMAGE_2_MODEL_ID
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

internal fun ImageEditParams.toOpenAIEditBody(codex: Boolean, identityReferences: Boolean): RequestBody {
    val modelId = model.modelId
    val fields = buildJsonObject {
        put("model", modelId)
        put("prompt", prompt)
        put("n", numOfImages)
        put("size", aspectRatio.openAIImageSize(modelId))
        if (identityReferences && !codex && modelId.supportsInputFidelity()) put("input_fidelity", "high")
    }.mergeCustomBody(customBody.filterNot { field ->
        (identityReferences && field.key in REFERENCE_MANAGED_FIELDS) ||
            (field.key == "input_fidelity" && (codex || (identityReferences && modelId.isGptImage2())))
    })

    if (codex) {
        // The Codex images endpoint consumes ordered data URLs in JSON.
        val body = buildJsonObject {
            fields.forEach { (key, value) -> put(key, value) }
            putJsonArray("images") {
                images.forEach { path ->
                    val image = referenceImageFile(path)
                    val mimeType = image.referenceImageMimeType()
                    add(buildJsonObject {
                        put("image_url", "data:$mimeType;base64,${image.readReferenceImageBase64()}")
                    })
                }
            }
        }
        return json.encodeToString(body).toRequestBody("application/json".toMediaType())
    }

    val body = MultipartBody.Builder().setType(MultipartBody.FORM)
    val imageFieldName = if (images.size == 1) "image" else "image[]"
    images.forEachIndexed { index, path ->
        val image = referenceImageFile(path)
        body.addFormDataPart(
            imageFieldName,
            "image-${index + 1}.${image.extension.lowercase()}",
            image.asRequestBody(image.referenceImageMimeType().toMediaType()),
        )
    }
    fields.forEach { (key, value) ->
        body.addFormDataPart(key, (value as? JsonPrimitive)?.contentOrNull ?: value.toString())
    }
    return body.build()
}

internal fun ImageAspectRatio.openAIImageSize(modelId: String): String = when (this) {
    ImageAspectRatio.SQUARE -> "1024x1024"
    ImageAspectRatio.LANDSCAPE -> if (modelId.isGptImage2()) "1536x864" else "1536x1024"
    ImageAspectRatio.PORTRAIT -> if (modelId.isGptImage2()) "864x1536" else "1024x1536"
}

private fun String.isGptImage2(): Boolean = substringAfterLast('/').lowercase().let { modelId ->
    modelId == GPT_IMAGE_2_MODEL_ID || modelId.startsWith("$GPT_IMAGE_2_MODEL_ID-")
}

private fun String.supportsInputFidelity(): Boolean = substringAfterLast('/').lowercase().let { modelId ->
    modelId == "gpt-image-1.5" || modelId.startsWith("gpt-image-1.5-")
}

private val REFERENCE_MANAGED_FIELDS = setOf("model", "prompt", "image", "image[]", "images")
