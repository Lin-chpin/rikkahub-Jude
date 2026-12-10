package me.rerere.rikkahub.ui.pages.extensions

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.export.ModeInjectionSerializer
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.LorebookFolder
import me.rerere.rikkahub.data.model.ModeInjectionFolder
import me.rerere.rikkahub.data.model.PromptInjection
import org.junit.Assert.assertEquals
import org.junit.Test

class PromptVMTest {
    @Test
    fun appendingModeInjectionsKeepsFoldersAndExistingAssignments() {
        val firstFolder = ModeInjectionFolder(name = "First")
        val secondFolder = ModeInjectionFolder(name = "Second")
        val firstInjection = PromptInjection.ModeInjection(name = "First prompt", folderId = firstFolder.id)
        val secondInjection = PromptInjection.ModeInjection(name = "Second prompt", folderId = secondFolder.id)
        val imported = ModeInjectionSerializer.importTextContent("导入设定", "Imported prompt.txt", "text/plain")
        val initial = Settings(
            modeInjections = listOf(firstInjection, secondInjection),
            modeInjectionFolders = listOf(firstFolder, secondFolder),
        )
        val (viewModel, storedSettings, scope) = createViewModel(initial)

        try {
            viewModel.appendModeInjections(listOf(imported))

            assertEquals(listOf(firstFolder, secondFolder), storedSettings.value.modeInjectionFolders)
            assertEquals(listOf(firstInjection, secondInjection, imported), storedSettings.value.modeInjections)
            assertEquals(firstFolder.id, storedSettings.value.modeInjections[0].folderId)
            assertEquals(secondFolder.id, storedSettings.value.modeInjections[1].folderId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun appendingLorebooksKeepsFoldersAndExistingAssignments() {
        val firstFolder = LorebookFolder(name = "First")
        val secondFolder = LorebookFolder(name = "Second")
        val firstBook = Lorebook(name = "First book", folderId = firstFolder.id)
        val secondBook = Lorebook(name = "Second book", folderId = secondFolder.id)
        val imported = Lorebook(name = "Imported book")
        val initial = Settings(
            lorebooks = listOf(firstBook, secondBook),
            lorebookFolders = listOf(firstFolder, secondFolder),
        )
        val (viewModel, storedSettings, scope) = createViewModel(initial)

        try {
            viewModel.appendLorebooks(listOf(imported))

            assertEquals(listOf(firstFolder, secondFolder), storedSettings.value.lorebookFolders)
            assertEquals(listOf(firstBook, secondBook, imported), storedSettings.value.lorebooks)
            assertEquals(firstFolder.id, storedSettings.value.lorebooks[0].folderId)
            assertEquals(secondFolder.id, storedSettings.value.lorebooks[1].folderId)
        } finally {
            scope.cancel()
        }
    }

    private fun createViewModel(
        initialSettings: Settings,
    ): Triple<PromptVM, MutableStateFlow<Settings>, CoroutineScope> {
        val storedSettings = MutableStateFlow(initialSettings)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val updater = PromptSettingsUpdater { transform ->
            storedSettings.value = transform(storedSettings.value)
        }
        return Triple(
            PromptVM(storedSettings, updater, scope),
            storedSettings,
            scope,
        )
    }
}
