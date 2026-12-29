package me.rerere.rikkahub.data.files

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserGuideSyncTest {
    @Test fun deletionAfterMigratingACustomCopySurvivesRestart() {
        val refresh = shouldRefreshGuide(null, "custom", "bundled")
        assertFalse(refresh)
        val marker = guideSyncMarker(null, "custom", "bundled", refresh)
        assertFalse(shouldRefreshGuide(marker, null, "bundled"))
        assertFalse(shouldRefreshGuide(marker, null, "next version"))
        assertFalse(shouldRefreshGuide(marker, "custom", "next version"))
    }

    @Test fun onlyInstallsOrRefreshesUneditedCopies() {
        assertTrue(shouldRefreshGuide(null, null, "new"))
        assertTrue(shouldRefreshGuide("old", "old", "new"))
        assertFalse(shouldRefreshGuide(null, "custom", "new"))
        assertFalse(shouldRefreshGuide("old", null, "new"))
        assertFalse(shouldRefreshGuide("old", "edited", "new"))
        assertFalse(shouldRefreshGuide("new", "new", "new"))
        assertFalse(shouldRefreshGuide(null, "new", "new"))
    }
}
