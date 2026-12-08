package me.rerere.rikkahub.data.datastore

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.files.FilesManager

internal class ImageReferenceStore(
    private val settingsStore: SettingsStore,
    private val filesManager: FilesManager,
) {
    val settings = settingsStore.settingsFlow

    suspend fun previewPath(path: String): String? = withContext(Dispatchers.IO) {
        filesManager.findImageReferencePath(path)
    }

    suspend fun setEnabled(enabled: Boolean) {
        settingsStore.update { it.copy(imageReferenceConfig = it.imageReferenceConfig.copy(enabled = enabled)) }
    }

    suspend fun setSlotEnabled(assistantId: String?, enabled: Boolean) {
        settingsStore.update { settings ->
            val config = settings.imageReferenceConfig
            val updated = if (assistantId == null) config.copy(userEnabled = enabled) else config.copy(
                assistantRefs = config.assistantRefs.map { reference ->
                    if (reference.assistantId == assistantId) reference.copy(enabled = enabled) else reference
                },
            )
            settings.copy(imageReferenceConfig = updated)
        }
    }

    suspend fun save(uri: Uri, assistantId: String?, replacing: Boolean) = withContext(NonCancellable) {
        val path = filesManager.copyImageReference(uri)
        var previousPath: String? = null
        try {
            settingsStore.update { settings ->
                val config = settings.imageReferenceConfig
                if (assistantId == null) {
                    previousPath = config.userImagePath
                    settings.copy(imageReferenceConfig = config.copy(userImagePath = path))
                } else {
                    val reference = config.assistantRefs.firstOrNull { it.assistantId == assistantId }
                    if (reference != null && !replacing) throw AssistantReferenceAlreadyBound()
                    if (settings.assistants.none { it.id.toString() == assistantId } ||
                        (replacing && reference == null)
                    ) {
                        throw AssistantReferenceUnavailable()
                    }
                    previousPath = reference?.imagePath
                    val updatedRefs = if (reference == null) {
                        config.assistantRefs + AssistantImageReference(assistantId, path)
                    } else {
                        config.assistantRefs.map { saved ->
                            if (saved.assistantId == assistantId) saved.copy(imagePath = path) else saved
                        }
                    }
                    settings.copy(imageReferenceConfig = config.copy(assistantRefs = updatedRefs))
                }
            }
        } catch (error: Throwable) {
            filesManager.deleteImageReference(path)
            throw error
        }
        previousPath?.let { filesManager.deleteImageReference(it) }
    }

    suspend fun delete(assistantId: String?) = withContext(NonCancellable) {
        var paths = emptyList<String>()
        settingsStore.update { settings ->
            val config = settings.imageReferenceConfig
            val updated = if (assistantId == null) {
                paths = listOfNotNull(config.userImagePath)
                config.copy(userImagePath = null, userEnabled = true)
            } else {
                paths = config.assistantRefs.filter { it.assistantId == assistantId }.map { it.imagePath }
                config.copy(assistantRefs = config.assistantRefs.filterNot { it.assistantId == assistantId })
            }
            settings.copy(imageReferenceConfig = updated)
        }
        paths.forEach { filesManager.deleteImageReference(it) }
    }
}

internal class AssistantReferenceAlreadyBound : IllegalStateException()
internal class AssistantReferenceUnavailable : IllegalStateException()
