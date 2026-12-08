package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.MutablePreferences
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.model.ModeInjectionFolder
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

internal data class ModeInjectionFoldersDecodeResult(
    val folders: List<ModeInjectionFolder>,
    val error: Throwable? = null,
)

internal fun decodeModeInjectionFolders(raw: String?): ModeInjectionFoldersDecodeResult {
    if (raw == null) return ModeInjectionFoldersDecodeResult(emptyList())
    return runCatching { JsonInstant.decodeFromString<List<ModeInjectionFolder>>(raw) }
        .fold(
            onSuccess = { ModeInjectionFoldersDecodeResult(it) },
            onFailure = { ModeInjectionFoldersDecodeResult(emptyList(), it) },
        )
}

internal fun normalizeModeInjectionAssignments(
    injections: List<PromptInjection.ModeInjection>,
    validFolderIds: Set<Uuid>,
    preserveUnknownFolderIds: Boolean,
): List<PromptInjection.ModeInjection> = injections
    .distinctBy { it.id }
    .map { injection ->
        if (preserveUnknownFolderIds) injection
        else injection.copy(folderId = injection.folderId?.takeIf { it in validFolderIds })
    }

internal fun persistModeInjectionFolders(preferences: MutablePreferences, settings: Settings) {
    // A malformed value is not an empty user choice; preserve it until a replacement list exists.
    if (!settings.modeInjectionFoldersDecodeFailed || settings.modeInjectionFolders.isNotEmpty()) {
        preferences[SettingsStore.MODE_INJECTION_FOLDERS] = JsonInstant.encodeToString(settings.modeInjectionFolders)
    }
}
