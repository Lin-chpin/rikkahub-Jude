package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.ui.selectFeatureGuides
import org.junit.Assert.assertEquals
import org.junit.Test

class FeatureUpdateGuideTest {
    private val keys = listOf("settings_lookup_v1", "inline_translation_v1")

    @Test fun upgradePreservesRegistryOrderAndSkipsSeenPages() {
        assertEquals(keys, selectFeatureGuides(1, 2, keys, emptySet()).pending)
        assertEquals(keys.drop(1), selectFeatureGuides(1, 2, keys, setOf(keys.first())).pending)
        assertEquals(emptyList<String>(), selectFeatureGuides(1, 2, keys, keys.toSet()).pending)
    }

    @Test fun freshInstallResolvesAllWithoutShowingHistory() {
        val result = selectFeatureGuides(1, 1, keys, emptySet())
        assertEquals(keys, result.markSeen)
        assertEquals(emptyList<String>(), result.pending)
    }
}
