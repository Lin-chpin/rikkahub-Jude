package me.rerere.rikkahub.data.export

import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class LorebookOwnershipImportTest {
    @Test
    fun `standalone imported memory book receives new identities and no scope ownership`() {
        val entry = PromptInjection.RegexInjection(
            name = "event", content = "fact", keywords = listOf("place"),
            injectDepth = 5, position = InjectionPosition.AT_DEPTH, role = MessageRole.USER,
        )
        val original = Lorebook(
            name = "renamed", description = "description", enabled = false,
            folderId = Uuid.random(), entries = listOf(entry),
            emergentMemoryOwnerKey = "conversation:${Uuid.random()}",
        )
        val imported = requireNotNull(LorebookSerializer.tryImportNative(LorebookSerializer.exportToJson(original)))
        assertNotEquals(original.id, imported.id)
        assertNull(imported.emergentMemoryOwnerKey)
        assertNull(imported.folderId)
        assertNotEquals(entry.id, imported.entries.single().id)
        assertEquals(entry.copy(id = imported.entries.single().id), imported.entries.single())
        assertEquals(original.name, imported.name)
        assertEquals(original.description, imported.description)
        assertFalse(imported.enabled)
        assertNotNull(original.emergentMemoryOwnerKey)
        assertNotNull(original.folderId)
    }

    @Test
    fun `legacy standalone books without ownership still import as ordinary lorebooks`() {
        val json = """{"version":1,"type":"lorebook","data":{"name":"legacy","entries":[]}}"""
        val imported = requireNotNull(LorebookSerializer.tryImportNative(json))
        assertEquals("legacy", imported.name)
        assertNull(imported.emergentMemoryOwnerKey)
    }
}
