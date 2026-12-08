package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.util.mergeCustomBody

internal val ImageAspectRatio.geminiRatio: String
    get() = when (this) {
        ImageAspectRatio.SQUARE -> "1:1"
        ImageAspectRatio.LANDSCAPE -> "16:9"
        ImageAspectRatio.PORTRAIT -> "9:16"
    }

internal fun ImageGenerationParams.toGeminiImageRequest(): JsonObject {
    val nativeRequest = buildJsonObject {
        putJsonArray("contents") {
            add(buildJsonObject {
                put("role", "user")
                putJsonArray("parts") {
                    referenceImages.forEach { path ->
                        val image = referenceImageFile(path)
                        val mimeType = image.referenceImageMimeType()
                        add(buildJsonObject {
                            putJsonObject("inlineData") {
                                put("mimeType", mimeType)
                                put("data", image.readReferenceImageBase64())
                            }
                        })
                    }
                    add(buildJsonObject { put("text", prompt) })
                }
            })
        }
        putJsonObject("generationConfig") {
            putJsonArray("responseModalities") { add("IMAGE") }
            putJsonObject("imageConfig") { put("aspectRatio", aspectRatio.geminiRatio) }
        }
    }
    if (referenceImages.isEmpty()) return nativeRequest.mergeCustomBody(customBody)

    // A custom contents array would replace the ordered identity references.
    return nativeRequest.mergeCustomBody(customBody.filterNot { it.key == "contents" })
        .mergeCustomBody(
            listOf(CustomBody("generationConfig", nativeRequest.getValue("generationConfig"))),
        )
}

internal fun parseGeminiGeneratedImages(response: JsonObject): List<ImageGenerationItem> =
    (response["candidates"] as? JsonArray).orEmpty().flatMap { candidate ->
        val content = (candidate as? JsonObject)?.get("content") as? JsonObject
        (content?.get("parts") as? JsonArray).orEmpty().mapNotNull { part ->
            val obj = part as? JsonObject ?: return@mapNotNull null
            if ((obj["thought"] as? JsonPrimitive)?.booleanOrNull == true) return@mapNotNull null
            val data = (obj["inlineData"] ?: obj["inline_data"]) as? JsonObject ?: return@mapNotNull null
            val encoded = data["data"]?.jsonPrimitive?.contentOrNull
                ?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            ImageGenerationItem(
                data = encoded,
                mimeType = (data["mimeType"] ?: data["mime_type"])?.jsonPrimitive?.contentOrNull ?: "image/png",
            )
        }
    }
