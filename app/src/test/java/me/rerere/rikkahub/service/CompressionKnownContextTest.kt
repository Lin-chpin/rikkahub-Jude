package me.rerere.rikkahub.service

import java.io.File
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.model.*
import org.junit.Assert.*
import org.junit.Test

class CompressionKnownContextTest {
    @Test
    fun `independent persona excludes foreign books and triggered memories from already known context`() {
        val assistant = Assistant(allowConversationSystemPrompt = true)
        val conversation = Conversation(assistantId = assistant.id, messageNodes = emptyList(), customSystemPrompt = "independent persona")
        val resident = PromptInjection.RegexInjection(content = "own resident setting", constantActive = true)
        val keyword = PromptInjection.RegexInjection(content = "own event must be summarized", keywords = listOf("topic"))
        val own = Lorebook(entries = listOf(resident, keyword), emergentMemoryOwnerKey = emergentMemoryConversationOwnerKey(conversation.id))
        val inherited = Lorebook(entries = listOf(resident.copy(content = "assistant setting must be absent")),
            emergentMemoryOwnerKey = emergentMemoryAssistantOwnerKey(assistant.id))
        val foreign = Lorebook(entries = listOf(resident.copy(content = "foreign setting must be absent")),
            emergentMemoryOwnerKey = emergentMemoryConversationOwnerKey(kotlin.uuid.Uuid.random()))
        val settings = Settings.dummy().copy(lorebooks = listOf(own, inherited, foreign))
        val selected = assistant.copy(lorebookIds = setOf(own.id, inherited.id, foreign.id))
        val result = compressionKnownContext(settings, selected, conversation, emptyList(), emptyList(), null)
        assertTrue("own resident setting" in result)
        assertFalse("own event must be summarized" in result)
        assertFalse("assistant setting must be absent" in result)
        assertFalse("foreign setting must be absent" in result)

        val deselected = compressionKnownContext(settings, selected.copy(allowConversationPromptInjection = true),
            conversation.copy(lorebookIds = emptySet()), emptyList(), emptyList(), null)
        assertFalse("own resident setting" in deselected)
    }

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
