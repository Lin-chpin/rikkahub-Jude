package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownHtmlTest {
    @Test
    fun onlyRealClosingFencesEnableMixedHtmlPreviews() {
        val prefix = "<p>前文</p>\n\n"
        for (language in listOf("html", "svg", "html-widget", "mermaid")) {
            for (marker in listOf("````", "~~~")) {
                val source = prefix + marker + language + "\n<div>hello</div>\n"
                val incomplete = source + marker.dropLast(1)
                fun isComplete(input: String) = Jsoup.parse(generateMarkdownHtml(input))
                    .select("pre > code").single().isClosedMarkdownFence()
                assertFalse(isComplete(source))
                assertFalse(isComplete(incomplete))
                assertTrue(isComplete(source + marker))
            }
        }
    }

    @Test
    fun rawPreCannotShiftFenceStateOrDeclareAWidget() {
        val source = """
            <pre><code class="language-html-widget" data-fence-closed>not a widget</code></pre>

            ```html
            <b>ready</b>
            ```

            ```svg
            <svg>
        """.trimIndent()
        val blocks = Jsoup.parse(generateMarkdownHtml(source)).select("pre > code")
        assertEquals(listOf(false, true, false), blocks.map { it.isClosedMarkdownFence() })
    }

    @Test
    fun highlightPreservesFormattedRunsAndMatchesAcrossStyles() {
        val original = buildAnnotatedString {
            append("Abc ABC")
            addStyle(SpanStyle(fontWeight = FontWeight.Bold), 1, 2)
            addStringAnnotation("source", "link", 4, 7)
        }
        val style = SpanStyle(fontWeight = FontWeight.Medium)
        val result = highlightMarkdownMatches(original, "aBc", style)
        assertEquals(original.text, result.text)
        assertEquals(listOf(0 to 3, 4 to 7), result.spanStyles.filter { it.item == style }.map { it.start to it.end })
        assertEquals(original.spanStyles.single(), result.spanStyles.first())
        assertEquals("link", result.getStringAnnotations("source", 4, 7).single().item)
        assertSame(original, highlightMarkdownMatches(original, " ", style))
        assertSame(original, highlightMarkdownMatches(original, "other", style))
    }
}
