package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.Screen
import org.junit.Assert.*
import org.junit.Test

class SettingsLookupTest {
    @Test fun abbreviationsTargetConcreteDestinations() {
        fun match(query: String) = lookupEntries.filter { it.matches(query, "", "") }.map { it.route }
        assertEquals(listOf(Screen.LookupSpeech(1)), match(" asr "))
        assertEquals(listOf(Screen.LookupSpeech(0)), match("TTS"))
        assertEquals(listOf(Screen.LookupModel(4)), match("oCr"))
        assertEquals(listOf(Screen.LookupModel(7)), match("MCP 语义"))
        assertEquals(listOf(Screen.SettingLiquidGlass), match("玻璃 模糊"))
        assertTrue(match("not-in-settings").isEmpty())
        assertTrue(lookupEntries.first().matches("设置 识别", "识别", "设置"))
    }

    @Test fun upgradeOnlyAndOnce() {
        assertTrue(shouldShowLookupGuide(10, 12, false))
        assertFalse(shouldShowLookupGuide(10, 12, true))
        assertFalse(shouldShowLookupGuide(10, 10, false))
    }
}
