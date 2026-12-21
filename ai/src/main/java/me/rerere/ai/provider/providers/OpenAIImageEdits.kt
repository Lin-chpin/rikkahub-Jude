package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.openai.GPT_IMAGE_2_MODEL_ID
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

private val dashScopeHosts = setOf(
    "dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "dashscope-us.aliyuncs.com",
    "cn-hongkong.dashscope.aliyuncs.com",
)
private val workspaceHost = Regex(
    """[a-z0-9-]+\.(cn-beijing|ap-southeast-1|us-east-1|eu-central-1|ap-northeast-1)\.maas\.aliyuncs\.com"""
)

// Relays may expose the same model IDs using standard OpenAI multipart edits.
fun ProviderSetting.OpenAI.bailianReferenceLimit(modelId: String): Int? {
    val limit = when (modelId) {
        "qwen-image-3.0", "qwen-image-3.0-pro" -> 3
        "qwen-image-2.1-pro", "qwen-image-2.1-turbo" -> 10
        else -> return null
    }
    if (authType != OpenAIAuthType.API_KEY) return null
    val url = baseUrl.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.port != 443 || url.query != null || url.fragment != null ||
        url.encodedPath.trimEnd('/') != "/compatible-mode/v1"
    ) return null
    return limit.takeIf { url.host in dashScopeHosts || workspaceHost.matches(url.host) }
}

internal fun ImageEditParams.toOpenAIEditBody(
    codex: Boolean,
    identityReferences: Boolean,
    bailianLimit: Int? = null,
): RequestBody {
    val modelId = model.modelId
    val protectReferences = identityReferences || bailianLimit != null
    val fields = buildJsonObject {
        put("model", modelId)
        put("prompt", prompt)
        put("n", numOfImages)
        put("size", aspectRatio.openAIImageSize(modelId))
        if (identityReferences && modelId.supportsInputFidelity()) put("input_fidelity", "high")
    }.mergeCustomBody(customBody.filterNot { field ->
        protectReferences && (field.key in REFERENCE_MANAGED_FIELDS || field.key == "input_fidelity")
    })

    if (bailianLimit != null) {
        require(images.size in 1..bailianLimit) { "$modelId 最多支持 $bailianLimit 张输入图，请减少选图或参考图。" }
        val files = images.map { path ->
            val file = referenceImageFile(path)
            require(file.length() <= 10L * 1024 * 1024) { "百炼单张参考图不能超过 10 MB。" }
            file to file.referenceImageMimeType()
        }
        // Write each data URL separately to avoid keeping up to ten encoded images in memory.
        return object : RequestBody() {
            override fun contentType() = "application/json".toMediaType()

            override fun writeTo(sink: okio.BufferedSink) {
                sink.writeUtf8(fields.toString().dropLast(1)).writeUtf8(",\"image\":")
                if (files.size > 1) sink.writeUtf8("[")
                files.forEachIndexed { index, (file, mime) ->
                    if (index > 0) sink.writeUtf8(",")
                    sink.writeUtf8("\"data:$mime;base64,")
                    sink.writeUtf8(file.readReferenceImageBase64())
                    sink.writeUtf8("\"")
                }
                if (files.size > 1) sink.writeUtf8("]")
                sink.writeUtf8("}")
            }
        }
    }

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
    modelId == "gpt-image-1" ||
        modelId == "gpt-image-1.5" || modelId.startsWith("gpt-image-1.5-")
}

private val REFERENCE_MANAGED_FIELDS = setOf("model", "prompt", "image", "image[]", "images")
