package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.serialization.decodeFromString
import me.rerere.rikkahub.data.model.ModeInjectionFolder
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ModeInjectionFolderPersistenceTest {
    @Test
    fun modeInjectionFolderDecodesWhenLegacyJsonOmitsName() {
        val id = Uuid.random()
        val decoded = JsonInstant.decodeFromString<ModeInjectionFolder>("""{"id":"$id"}""")

        assertEquals(id, decoded.id)
        assertEquals("", decoded.name)
    }

    @Test
    fun malformedFoldersAreDistinctFromAValidEmptyList() {
        val validEmpty = decodeModeInjectionFolders("[]")
        val malformed = decodeModeInjectionFolders("not-json")

        assertTrue(validEmpty.folders.isEmpty())
        assertNull(validEmpty.error)
        assertTrue(malformed.folders.isEmpty())
        assertTrue(malformed.error != null)
    }

    @Test
    fun malformedFolderJsonPreservesAssignmentsAndRawPreferenceDuringUnrelatedUpdates() {
        val folderId = Uuid.random()
        val injection = PromptInjection.ModeInjection(folderId = folderId)
        val decoded = decodeModeInjectionFolders("broken")
        val current = Settings(
            modeInjections = listOf(injection),
            modeInjectionFolders = decoded.folders,
            modeInjectionFoldersDecodeFailed = decoded.error != null,
        ).withUpdateBaseline()
        val requested = current.copy(themeId = "ocean")
        val merged = mergeSettingsUpdate(current, requested)
        val preserved = normalizeModeInjectionAssignments(
            injections = merged.modeInjections,
            validFolderIds = emptySet(),
            preserveUnknownFolderIds = merged.modeInjectionFoldersDecodeFailed,
        )
        val preferences = mutablePreferencesOf(
            SettingsStore.MODE_INJECTION_FOLDERS to "broken",
        )

        persistModeInjectionFolders(preferences, merged)

        assertTrue(merged.modeInjectionFoldersDecodeFailed)
        assertEquals(folderId, preserved.single().folderId)
        assertEquals("broken", preferences[SettingsStore.MODE_INJECTION_FOLDERS])
    }

    @Test
    fun validFolderDeletionClearsAssignmentsAndAnExplicitReplacementRepairsCorruptJson() {
        val folderId = Uuid.random()
        val injection = PromptInjection.ModeInjection(folderId = folderId)
        val unbound = normalizeModeInjectionAssignments(
            injections = listOf(injection),
            validFolderIds = emptySet(),
            preserveUnknownFolderIds = false,
        )
        val folder = ModeInjectionFolder(id = Uuid.random(), name = "Recovery")
        val preferences = mutablePreferencesOf(
            SettingsStore.MODE_INJECTION_FOLDERS to "broken",
        )

        persistModeInjectionFolders(
            preferences,
            Settings(
                modeInjectionFolders = listOf(folder),
                modeInjectionFoldersDecodeFailed = true,
            ),
        )

        assertNull(unbound.single().folderId)
        val repaired = decodeModeInjectionFolders(preferences[SettingsStore.MODE_INJECTION_FOLDERS])
        assertEquals(listOf(folder), repaired.folders)
        assertNull(repaired.error)
        assertFalse(repaired.folders.isEmpty())
    }

    @Test
    fun explicitFolderRepairKeepsUnknownAssignmentsDuringTheRepairWrite() {
        val folderId = Uuid.random()
        val injection = PromptInjection.ModeInjection(folderId = folderId)
        val corruptCurrent = Settings(
            modeInjections = listOf(injection),
            modeInjectionFoldersDecodeFailed = true,
        ).withUpdateBaseline()
        val repairedFolder = ModeInjectionFolder(name = "Recovered")
        val requested = corruptCurrent.copy(modeInjectionFolders = listOf(repairedFolder))
        val merged = mergeSettingsUpdate(corruptCurrent, requested)
        val assignments = normalizeModeInjectionAssignments(
            injections = merged.modeInjections,
            validFolderIds = merged.modeInjectionFolders.mapTo(mutableSetOf()) { it.id },
            preserveUnknownFolderIds = merged.modeInjectionFoldersDecodeFailed,
        )

        assertTrue(merged.modeInjectionFoldersDecodeFailed)
        assertEquals(folderId, assignments.single().folderId)
    }
}
