package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.datastore.ImageReferenceConfig

internal enum class ImageReferenceSubject { USER, ASSISTANT }

internal data class ResolvedImageReference(
    val paths: List<String>,
    val promptPrefix: String,
    val subjects: Set<ImageReferenceSubject>,
)

internal fun resolveImageReference(
    config: ImageReferenceConfig,
    assistantId: String,
    assistantName: String,
    subjects: Set<ImageReferenceSubject>,
): ResolvedImageReference? {
    if (!config.enabled) return null

    val userPath = config.userImagePath?.takeIf {
        config.userEnabled && ImageReferenceSubject.USER in subjects
    }
    val assistantPath = if (ImageReferenceSubject.ASSISTANT in subjects) {
        config.assistantRefs.firstOrNull { it.assistantId == assistantId && it.enabled }?.imagePath
    } else {
        null
    }

    val name = assistantName.trim().ifBlank { "the assistant" }
    val prefix = when {
        userPath != null && assistantPath != null ->
            "Reference image 1 is the user, and Reference image 2 is $name. Keep the two identities strictly separate. Use each reference only to preserve that person's recognizable facial identity, skin tone, and defining hair color and features. Follow each requested pose, head angle, expression, gaze, framing, clothing, lighting, and background; do not copy the reference photo's pose, expression, gaze, framing, or background unless requested."

        userPath != null ->
            "Reference image 1 is the user. Use it only to preserve the user's recognizable facial identity, skin tone, and defining hair color and features. Follow the requested pose, head angle, expression, gaze, framing, clothing, lighting, and background; do not copy the reference photo's pose, expression, gaze, framing, or background unless requested."

        assistantPath != null ->
            "Reference image 1 is $name. Use it only to preserve ${name}'s recognizable facial identity, skin tone, and defining hair color and features. Follow the requested pose, head angle, expression, gaze, framing, clothing, lighting, and background; do not copy the reference photo's pose, expression, gaze, framing, or background unless requested."

        else -> return null
    }
    return ResolvedImageReference(
        paths = listOfNotNull(userPath, assistantPath),
        promptPrefix = prefix,
        subjects = buildSet {
            if (userPath != null) add(ImageReferenceSubject.USER)
            if (assistantPath != null) add(ImageReferenceSubject.ASSISTANT)
        },
    )
}
