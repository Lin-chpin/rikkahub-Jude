package me.rerere.rikkahub.ui.components.richtext

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InteractiveWidgetHtmlBuilderTest {
    @Test
    fun configureActionsDoesNotRequireBothButtons() {
        assertNull(widgetActions(" ", "label", null))
        assertNull(widgetActions("x".repeat(4097), null, null))
        assertEquals(WidgetActions("", "回答", "草稿"), widgetActions(null, "", " 草稿 "))
        assertEquals(WidgetActions("路线", "规划", ""), widgetActions(" 路线 ", "规划", null))
        val both = widgetActions("路线", "规划", "x".repeat(3000))!!
        assertEquals(WIDGET_PROMPT_MAX_LENGTH, both.draft.length)
        val html = buildInteractiveWidgetHtml("<div>demo</div>", sampleTheme)
        assertTrue(html.contains("RikkaWidgetNative.setActions("))
        assertTrue(html.contains("RikkaWidgetNative.sendPrompt("))
    }

    @Test
    fun cssPixelsAlreadyMatchDp() {
        assertEquals(80, widgetHeightDp(32))
        assertEquals(120, widgetHeightDp(120))
        assertEquals(210, widgetHeightDp(210))
        assertEquals(340, widgetHeightDp(540))
    }

    @Test
    fun rapidUserChoiceChangesAreNotDropped() {
        val gate = WidgetPromptCooldownGate(clockMs = { 500L })
        assertEquals("A", gate.accept("A"))
        assertNull(gate.accept("B"))
        gate.onUserTap()
        assertEquals("B", gate.accept("B"))
        assertNull(gate.accept("C"))
    }

    @Test
    fun policyPrecedesScriptsEvenWithAMisplacedHead() {
        val html = buildInteractiveWidgetHtml("<script>run()</script><head></head>", sampleTheme)
        assertTrue(html.indexOf("Content-Security-Policy") in 1 until html.indexOf("run()"))
    }

    @Test
    fun fragmentAndDocumentUseStandardsModeForShrinkingAfterScroll() {
        for (input in listOf("<div>hi</div>", "<html><body>hi</body></html>",
            "<!DOCTYPE html><html><head></head><body>hi</body></html>")) {
            val html = buildInteractiveWidgetHtml(input, sampleTheme)
            assertTrue(html.startsWith("<!doctype html><", ignoreCase = true))
            assertEquals(1, Regex("<!doctype", RegexOption.IGNORE_CASE).findAll(html).count())
            assertTrue(html.indexOf("<head>") in 1 until html.indexOf("hi</"))
        }
    }

    private val sampleTheme = WidgetThemeColors(
        bg = "#F6F7FB",
        surface = "#FFFFFF",
        surfaceVariant = "#EEF0F6",
        surfaceBorder = "#E1E4EE",
        text = "#1A1C22",
        textMuted = "#5D6272",
        primary = "#4F6EF7",
        primarySoft = "rgba(79,110,247,0.14)",
        primaryText = "#FFFFFF",
    )

    @Test
    fun `extractWidgetTitle returns title tag or fallback`() {
        assertEquals("倒计时卡片", extractWidgetTitle("<html><head><title>倒计时卡片</title></head><body></body></html>"))
        assertEquals("交互小组件", extractWidgetTitle("<div>no title</div>"))
    }

    @Test
    fun `buildInteractiveWidgetHtml injects CSP theme vars and RikkaWidget bridge`() {
        val output = buildInteractiveWidgetHtml(
            rawHtml = "<html><head><title>Demo</title></head><body><button>Hi</button></body></html>",
            theme = sampleTheme,
        )
        assertTrue(output.contains("Content-Security-Policy"))
        assertTrue(output.contains("connect-src 'none'"))
        assertTrue(output.contains("--primary:#4F6EF7"))
        assertTrue(output.contains("window.RikkaWidget"))
        assertTrue(output.contains("RikkaWidgetNative"))
        assertTrue(output.contains("ResizeObserver"))
    }

    @Test
    fun `WidgetPromptCooldownGate enforces cooldown blank check and max length`() {
        var now = 1_000L
        val gate = WidgetPromptCooldownGate(cooldownMs = 1_000L, maxLength = 10, clockMs = { now })

        assertNull(gate.accept("   "))
        assertEquals("hello", gate.accept("  hello  "))
        now = 1_500L
        assertNull(gate.accept("spam"))
        now = 2_000L
        assertEquals("1234567890", gate.accept("1234567890ABCDEF"))
    }

    @Test
    fun `Assistant serializes LocalToolOption InteractiveWidget round-trip`() {
        val assistant = Assistant(localTools = listOf(LocalToolOption.TimeInfo, LocalToolOption.InteractiveWidget))
        val encoded = Json.encodeToString(assistant)
        val decoded = Json.decodeFromString<Assistant>(encoded)
        assertEquals(listOf(LocalToolOption.TimeInfo, LocalToolOption.InteractiveWidget), decoded.localTools)
    }
}
