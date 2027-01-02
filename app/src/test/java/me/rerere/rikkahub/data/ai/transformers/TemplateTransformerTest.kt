package me.rerere.rikkahub.data.ai.transformers

import io.pebbletemplates.pebble.PebbleEngine
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.StringWriter

class TemplateTransformerTest {
    @Test
    fun unrelatedEditsReuseCompiledTemplateAndNextReadUsesUpdatedSource() {
        val first = Assistant(messageTemplate = "first {{ message }}")
        val second = Assistant(messageTemplate = "second")
        val id = first.id.toString()
        var settings = Settings(assistants = listOf(first, second))
        val loader = AssistantTemplateLoader { settings }
        val engine = PebbleEngine.Builder().loader(loader).autoEscaping(false).build()
        val original = loader.template(engine, id)

        settings = settings.copy(enableWebSearch = true, assistants = listOf(second, first.copy(name = "renamed")))
        assertSame(original, loader.template(engine, id))

        settings = settings.copy(assistants = listOf(first.copy(messageTemplate = "edited {{ message }}")))
        val result = StringWriter()
        loader.template(engine, id).evaluate(result, mapOf("message" to "value"))
        assertEquals("edited value", result.toString())
        assertFalse(loader.resourceExists(second.id.toString()))
    }
}
