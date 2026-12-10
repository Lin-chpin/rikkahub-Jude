package me.rerere.rikkahub.data.export

import me.rerere.rikkahub.data.model.PromptInjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ModeInjectionTextImportTest {
    @Test
    fun importsUtf8MultilineTextAndRemovesBom() {
        val content = "第一行中文\n第二行 🙂\n"
        val imported = ModeInjectionSerializer.importTextContent("\uFEFF$content", "模式设定.TXT", "application/octet-stream")

        assertEquals("模式设定", imported.name)
        assertEquals(content, imported.content)
    }

    @Test
    fun acceptsPlainTextMimeWithParametersAndUsesFallbackName() {
        val imported = ModeInjectionSerializer.importTextContent("角色设定", "", "text/plain; charset=utf-8")

        assertEquals("Mode Injection", imported.name)
        assertEquals("角色设定", imported.content)
    }

    @Test
    fun rejectsEmptyAndWhitespaceTextAfterBomRemoval() {
        listOf("", "\uFEFF", "\uFEFF \n\t").forEach { content ->
            val error = assertThrows(IllegalArgumentException::class.java) {
                ModeInjectionSerializer.importTextContent(content, "empty.txt", "text/plain")
            }
            assertEquals("Document contains no text", error.message)
        }
    }

    @Test
    fun nativeJsonTakesPrecedenceEvenWhenLabeledPlainTextOrTxt() {
        val original = PromptInjection.ModeInjection(name = "原模式", content = "原设定")
        val json = ModeInjectionSerializer.exportToJson(original)
        listOf("native.json", "native.txt", "native").forEach { name ->
            val imported = ModeInjectionSerializer.importTextContent("\uFEFF$json", name, "text/plain")
            assertEquals(original.name, imported.name)
            assertEquals(original.content, imported.content)
            assertNotEquals(original.id, imported.id)
        }
    }

    @Test
    fun malformedJsonFileIsNotSilentlyImportedAsText() {
        assertThrows(IllegalArgumentException::class.java) {
            ModeInjectionSerializer.importTextContent("not native JSON", "native.json", "text/plain")
        }
    }

    @Test
    fun unknownNonTextFileRemainsUnsupported() {
        assertThrows(IllegalArgumentException::class.java) {
            ModeInjectionSerializer.importTextContent("content", "unknown.bin", "application/octet-stream")
        }
    }
}
