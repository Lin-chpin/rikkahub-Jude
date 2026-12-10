package me.rerere.rikkahub.ui.pages.extensions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.LorebookFolder
import me.rerere.rikkahub.data.model.ModeInjectionFolder
import me.rerere.rikkahub.data.model.PromptInjection

internal fun interface PromptSettingsUpdater {
    suspend fun update(transform: (Settings) -> Settings)
}

private data class PromptVMDependencies(
    val settingsFlow: Flow<Settings>,
    val updater: PromptSettingsUpdater,
    val scope: CoroutineScope? = null,
)

class PromptVM private constructor(
    private val dependencies: PromptVMDependencies,
) : ViewModel() {
    constructor(settingsStore: SettingsStore) : this(
        PromptVMDependencies(
            settingsFlow = settingsStore.settingsFlow,
            updater = PromptSettingsUpdater { transform -> settingsStore.update(transform) },
        )
    )

    internal constructor(
        settingsFlow: Flow<Settings>,
        updater: PromptSettingsUpdater,
        scope: CoroutineScope,
    ) : this(PromptVMDependencies(settingsFlow, updater, scope))

    private val updateScope = dependencies.scope ?: viewModelScope

    val settings = dependencies.settingsFlow
        .stateIn(updateScope, SharingStarted.Lazily, Settings.dummy())

    fun updateSettings(settings: Settings) {
        updateLatest { settings }
    }

    fun appendModeInjections(imported: List<PromptInjection.ModeInjection>) {
        updateLatest { it.copy(modeInjections = it.modeInjections + imported) }
    }

    fun updateModeInjectionsOnly(injections: List<PromptInjection.ModeInjection>) {
        updateLatest { it.copy(modeInjections = injections) }
    }

    fun updateModeInjectionFoldersOnly(folders: List<ModeInjectionFolder>) {
        updateLatest { it.copy(modeInjectionFolders = folders) }
    }

    fun appendLorebooks(imported: List<Lorebook>) {
        updateLatest { it.copy(lorebooks = it.lorebooks + imported) }
    }

    fun updateLorebooksOnly(lorebooks: List<Lorebook>) {
        updateLatest { it.copy(lorebooks = lorebooks) }
    }

    fun updateLorebookFoldersOnly(folders: List<LorebookFolder>) {
        updateLatest { it.copy(lorebookFolders = folders) }
    }

    private fun updateLatest(transform: (Settings) -> Settings) {
        updateScope.launch {
            dependencies.updater.update(transform)
        }
    }

    fun updateModeInjections(
        injections: List<PromptInjection.ModeInjection>,
        folders: List<ModeInjectionFolder>,
    ) {
        updateLatest { it.copy(modeInjections = injections, modeInjectionFolders = folders) }
    }

    fun updateLorebooks(lorebooks: List<Lorebook>, folders: List<LorebookFolder>) {
        updateLatest { it.copy(lorebooks = lorebooks, lorebookFolders = folders) }
    }
}
