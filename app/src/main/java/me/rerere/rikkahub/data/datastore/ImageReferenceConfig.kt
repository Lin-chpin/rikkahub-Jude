package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.Serializable

@Serializable
data class ImageReferenceConfig(
    val enabled: Boolean = false,
    val userImagePath: String? = null,
    val userEnabled: Boolean = true,
    val assistantRefs: List<AssistantImageReference> = emptyList(),
)

@Serializable
data class AssistantImageReference(
    val assistantId: String,
    val imagePath: String,
    val enabled: Boolean = true,
)
