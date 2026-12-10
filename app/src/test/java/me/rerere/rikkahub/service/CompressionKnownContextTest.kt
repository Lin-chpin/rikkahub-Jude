package me.rerere.rikkahub.service

import java.io.File
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.model.*
import org.junit.Assert.*
import org.junit.Test

class CompressionKnownContextTest {
    @Test
    fun `reference uses effective conversation overrides enabled memory resident lore and skill descriptions`() {
        val mode = PromptInjection.ModeInjection(name = "mode", content = "resident mode")
        val resident = PromptInjection.RegexInjection(content = "resident lore", constantActive = true)
        val keyword = PromptInjection.RegexInjection(content = "keyword lore secret", keywords = listOf("hello"))
        val wrongModel = resident.copy(content = "wrong model", modelConditionRegex = "other-model")
        val book = Lorebook(entries = listOf(resident, keyword, wrongModel))
        val assistant = Assistant(systemPrompt = "assistant persona", enableMemory = true,
            allowConversationSystemPrompt = true, allowConversationPromptInjection = true,
            enabledSkills = setOf("drawing"))
        val conversation = Conversation(assistantId = assistant.id, messageNodes = emptyList(),
            customSystemPrompt = "conversation persona", modeInjectionIds = setOf(mode.id), lorebookIds = setOf(book.id))
        val settings = Settings.dummy().copy(modeInjections = listOf(mode), lorebooks = listOf(book))
        val result = compressionKnownContext(settings, assistant, conversation,
            listOf(AssistantMemory(1, "long-term fact")),
            listOf(SkillMetadata("drawing", "draw pictures", skillDir = File("unused"))), "chat-model")
        listOf("<already_known_do_not_repeat>", "conversation persona", "resident mode", "resident lore",
            "long-term fact", "drawing", "draw pictures", "never reproduce lorebook source text").forEach { assertTrue(it, it in result) }
        listOf("assistant persona", "keyword lore secret", "wrong model").forEach { assertFalse(it, it in result) }
        assertNull(conversation.compressedSummary)
    }

    @Test
    fun `disabled memory and unrelated modes skills do not enter the reference`() {
        val assistant = Assistant(systemPrompt = "persona")
        val result = compressionKnownContext(Settings.dummy(), assistant,
            Conversation(assistantId = assistant.id, messageNodes = emptyList()),
            listOf(AssistantMemory(1, "private memory")),
            listOf(SkillMetadata("disabled", "private skill", skillDir = File("unused"))), null)
        assertTrue("persona" in result)
        assertFalse("private memory" in result)
        assertFalse("private skill" in result)
    }
}
