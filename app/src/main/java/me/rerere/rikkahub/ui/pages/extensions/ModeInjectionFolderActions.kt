package me.rerere.rikkahub.ui.pages.extensions

import me.rerere.rikkahub.data.model.PromptInjection
import kotlin.uuid.Uuid

internal fun assignModeInjectionsToFolder(
    injections: List<PromptInjection.ModeInjection>,
    selectedIds: Set<String>,
    folderId: Uuid?,
): List<PromptInjection.ModeInjection> = injections.map { injection ->
    if (injection.id.toString() in selectedIds) injection.copy(folderId = folderId) else injection
}
