package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.voice.hasConfiguredVoiceCallOcr
import me.rerere.rikkahub.utils.JsonInstant

private val imageDescriptionRegex = Regex("\\[image_desc\\]([\\s\\S]*?)\\[/image_desc\\]", RegexOption.IGNORE_CASE)

internal fun parseMomentReaction(text: String): MomentsImageReaction? {
    val jsonText = text.extractJsonObject() ?: return null
    return runCatching {
        val obj = JsonInstant.parseToJsonElement(jsonText).jsonObject
        MomentsImageReaction(
            liked = obj["like"]?.jsonPrimitive?.booleanOrNull
                ?: obj["liked"]?.jsonPrimitive?.booleanOrNull
                ?: false,
            comment = obj["comment"]?.jsonPrimitive?.contentOrNull
                ?: obj["reply_content"]?.jsonPrimitive?.contentOrNull
                ?: "",
            imageDescription = imageDescriptionRegex.findAll(text).lastOrNull()?.groupValues?.get(1)?.trim()?.take(1000),
        )
    }.getOrNull()
}

internal data class MomentsImageReaction(
    val liked: Boolean,
    val comment: String,
    val imageDescription: String? = null,
)

internal sealed interface MomentsReactionAttempt {
    data class Ready(val reaction: MomentsImageReaction) : MomentsReactionAttempt
    data object EmptyText : MomentsReactionAttempt
    data object InvalidResponse : MomentsReactionAttempt
}

internal sealed interface MomentsOcrAttempt {
    data class Success(val description: String) : MomentsOcrAttempt
    data class Failed(val detail: String) : MomentsOcrAttempt
}

internal sealed interface MomentsImageReactionResolution {
    data class Ready(val reaction: MomentsImageReaction) : MomentsImageReactionResolution
    data object OcrNotConfiguredAfterVisionFailure : MomentsImageReactionResolution
    data object OcrNotConfiguredWithoutVision : MomentsImageReactionResolution
    data class OcrFailed(val detail: String) : MomentsImageReactionResolution
    data object EmptyText : MomentsImageReactionResolution
    data object InvalidResponse : MomentsImageReactionResolution
}

internal suspend fun resolveMomentsImageReaction(
    directVisionSupported: Boolean,
    ocrConfigured: Boolean,
    directVisionAttempt: suspend () -> MomentsReactionAttempt,
    runOcr: suspend () -> MomentsOcrAttempt,
    textReaction: suspend (description: String) -> MomentsReactionAttempt,
): MomentsImageReactionResolution {
    var directVisionFailed = false
    if (directVisionSupported) {
        val direct = try {
            directVisionAttempt()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        when (direct) {
            is MomentsReactionAttempt.Ready -> return MomentsImageReactionResolution.Ready(direct.reaction)
            MomentsReactionAttempt.EmptyText, MomentsReactionAttempt.InvalidResponse, null ->
                directVisionFailed = true
        }
    }

    if (!ocrConfigured) {
        return if (directVisionFailed) {
            MomentsImageReactionResolution.OcrNotConfiguredAfterVisionFailure
        } else {
            MomentsImageReactionResolution.OcrNotConfiguredWithoutVision
        }
    }

    val ocr = try {
        runOcr()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        MomentsOcrAttempt.Failed(error.message ?: "Standalone OCR failed without additional details.")
    }
    val description = when (ocr) {
        is MomentsOcrAttempt.Failed -> return MomentsImageReactionResolution.OcrFailed(ocr.detail)
        is MomentsOcrAttempt.Success -> ocr.description.trim().takeIf(String::isNotBlank)
            ?: return MomentsImageReactionResolution.OcrFailed("OCR returned no image description.")
    }

    return when (val reaction = textReaction(description)) {
        is MomentsReactionAttempt.Ready -> MomentsImageReactionResolution.Ready(
            reaction.reaction.copy(
                imageDescription = reaction.reaction.imageDescription
                    ?.takeIf(String::isNotBlank)
                    ?: description.take(1000),
            )
        )
        MomentsReactionAttempt.EmptyText -> MomentsImageReactionResolution.EmptyText
        MomentsReactionAttempt.InvalidResponse -> MomentsImageReactionResolution.InvalidResponse
    }
}

internal fun String.extractJsonObject(): String? {
    val imageDescriptionBlock = Regex("\\[image_desc\\][\\s\\S]*?(?:\\[/image_desc\\]|$)", RegexOption.IGNORE_CASE)
    val cleaned = imageDescriptionBlock.replace(this, "")
        .replace("```json", "", ignoreCase = true)
        .replace("```", "")

    var start = 0
    while (start < cleaned.length) {
        if (cleaned[start] != '{') {
            start++
            continue
        }
        val end = cleaned.findBalancedJsonEnd(start)
        if (end == null) {
            start++
            continue
        }
        val candidate = cleaned.substring(start, end + 1)
        if (runCatching { JsonInstant.parseToJsonElement(candidate).jsonObject }.isSuccess) {
            return candidate
        }
        start++
    }
    return null
}

private fun String.findBalancedJsonEnd(start: Int): Int? {
    var depth = 0
    var inString = false
    var escaped = false
    for (index in start until length) {
        val char = this[index]
        if (inString) {
            when {
                escaped -> escaped = false
                char == '\\' -> escaped = true
                char == '"' -> inString = false
            }
            continue
        }
        when (char) {
            '"' -> inString = true
            '{' -> depth++
            '}' -> {
                depth--
                if (depth == 0) return index
            }
        }
    }
    return null
}

internal fun Settings.hasConfiguredVisionOcrModel(): Boolean = hasConfiguredVoiceCallOcr()
