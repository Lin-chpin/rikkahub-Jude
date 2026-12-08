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
            "Reference image 1 is the user, and Reference image 2 is $name. Keep the two identities strictly separate and preserve each person's exact facial features and appearance from their corresponding reference image."

        userPath != null ->
            "Reference image 1 is the user. Strictly preserve the user's exact facial features, hairstyle, and appearance from Reference image 1."

        assistantPath != null ->
            "Reference image 1 is $name. Strictly preserve ${name}'s exact facial features, hairstyle, and appearance from Reference image 1."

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
