package me.rerere.rikkahub.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiquidGlassReadabilityTest {
    @Test
    fun protectionIsOptInAndSurvivesTurningOffGlass() {
        val old = Json.decodeFromString<Settings>("""{"liquidGlassEnabled":true,"liquidGlassBlur":15}""")
        assertFalse(old.liquidGlassTextProtection)
        val disabled = old.copy(liquidGlassEnabled = false, liquidGlassTextProtection = true)
        val restored = Json.decodeFromString<Settings>(Json.encodeToString(disabled))
        assertTrue(restored.liquidGlassTextProtection)
        assertEquals(15, restored.liquidGlassBlur)
        assertEquals(Color.Transparent, LiquidGlassStyle(enabled = true).protectionColor(Color.White))
        assertEquals(Color.Transparent, LiquidGlassStyle(textProtection = true).protectionColor(Color.Black))
    }

    @Test
    fun lightAndDarkBackingsReduceWallpaperContrastWithoutChangingSliderMappings() {
        for (workspace in listOf(false, true)) {
            for (fraction in listOf(0f, 0.5f, 1f)) {
                val glass = LiquidGlassStyle(
                    enabled = true,
                    textProtection = true,
                    workspace = workspace,
                    opacity = fraction,
                    blurRadius = 60f * fraction,
                )
                assertEquals(fraction * 0.5f, glass.surfaceOpacity, 0.001f)
                assertEquals(fraction * 36f, glass.backgroundBlurRadius, 0.001f)
                val tint = Color.White.copy(alpha = glass.surfaceOpacity)
                val light = glass.protectionColor(Color.White)
                val dark = glass.protectionColor(Color.Black)
                assertEquals(if (workspace) 0.78f else 0.87f, dark.alpha, 0.004f)
                assertTrue(light.compositeOver(tint.compositeOver(Color.Black)).luminance() > 0.5f)
                assertTrue(dark.compositeOver(tint.compositeOver(Color.White)).luminance() < 0.1f)
            }
        }
    }
}
