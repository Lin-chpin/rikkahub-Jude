package me.rerere.rikkahub.service

import java.io.File
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.model.*
import org.junit.Assert.*
import org.junit.Test

class CompressionKnownContextTest {
    @Test
    fun `independent persona includes its entire triggerable bank but excludes foreign and disabled memories`() {
        val assistant = Assistant(allowConversationSystemPrompt = true)
        val conversation = Conversation(assistantId = assistant.id, messageNodes = emptyList(), customSystemPrompt = "independent persona")
        val resident = PromptInjection.RegexInjection(content = "own resident setting", constantActive = true)
        val keyword = PromptInjection.RegexInjection(name = "outing", content = "own event", keywords = listOf("sea", "park"),
            modelConditionRegex = "CHAT-MODEL", modelConditionIgnoreCase = true)
        val own = Lorebook(entries = listOf(
            resident, keyword,
            keyword.copy(enabled = false, content = "disabled memory"),
            keyword.copy(modelConditionRegex = "other-model", content = "model mismatch"),
            keyword.copy(keywords = listOf(" "), content = "blank trigger"),
            keyword.copy(useRegex = true, keywords = listOf("["), content = "invalid regex"),
        ), emergentMemoryOwnerKey = emergentMemoryConversationOwnerKey(conversation.id))
        val inherited = Lorebook(entries = listOf(resident.copy(content = "assistant setting must be absent")),
            emergentMemoryOwnerKey = emergentMemoryAssistantOwnerKey(assistant.id))
        val foreign = Lorebook(entries = listOf(resident.copy(content = "foreign setting must be absent")),
            emergentMemoryOwnerKey = emergentMemoryConversationOwnerKey(kotlin.uuid.Uuid.random()))
        val settings = Settings.dummy().copy(lorebooks = listOf(own, inherited, foreign))
        val selected = assistant.copy(lorebookIds = setOf(own.id, inherited.id, foreign.id))
        val result = compressionKnownContext(settings, selected, conversation, emptyList(), emptyList(), "chat-model")
        assertTrue("own resident setting" in result.promptSection)
        assertTrue("Emergent memory bank:" in result.promptSection)
        assertTrue("[outing] (keywords: sea, park): own event" in result.promptSection)
        assertEquals(listOf(resident.content, keyword.content), result.dedupeTargets.map { it.body })
        assertEquals(MemoryDedupeTarget(true, "outing", keyword.keywords, keyword.content), result.dedupeTargets.last())
        listOf("assistant setting must be absent", "foreign setting must be absent", "disabled memory",
            "model mismatch", "blank trigger", "invalid regex").forEach { assertFalse(it, it in result.promptSection) }

        val deselected = compressionKnownContext(settings, selected.copy(allowConversationPromptInjection = true),
            conversation.copy(lorebookIds = emptySet()), emptyList(), emptyList(), "chat-model")
        assertFalse("own resident setting" in deselected.promptSection)
        assertTrue(deselected.dedupeTargets.isEmpty())
    }

    @Test
    fun `assistant bank is available independently of long term memory and ordinary keyword lore`() {
        val assistant = Assistant(enableMemory = false)
        val entry = PromptInjection.RegexInjection(name = "约定", content = "周五一起散步", keywords = listOf("周五"))
        val own = Lorebook(entries = listOf(entry), emergentMemoryOwnerKey = emergentMemoryAssistantOwnerKey(assistant.id))
        val disabled = Lorebook(enabled = false, entries = listOf(entry.copy(content = "disabled book")),
            emergentMemoryOwnerKey = own.emergentMemoryOwnerKey)
        val ordinary = Lorebook(entries = listOf(entry.copy(content = "ordinary keyword entry")))
        val books = listOf(own, disabled, ordinary)
        val result = compressionKnownContext(
            Settings.dummy().copy(lorebooks = books), assistant.copy(lorebookIds = books.map { it.id }.toSet()),
            Conversation(assistantId = assistant.id, messageNodes = emptyList()),
            listOf(AssistantMemory(1, "hidden long-term")), emptyList(), null,
        )
        assertEquals(listOf(MemoryDedupeTarget(true, "约定", entry.keywords, entry.content)), result.dedupeTargets)
        assertTrue(entry.content in result.promptSection)
        listOf("disabled book", "ordinary keyword entry", "hidden long-term").forEach { assertFalse(it in result.promptSection) }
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
            "Long-term memories:", "long-term fact", "drawing", "draw pictures", "never reproduce lorebook source text",
            "已存入浮现记忆库", "one sentence").forEach { assertTrue(it, it in result.promptSection) }
        listOf("assistant persona", "keyword lore secret", "wrong model").forEach { assertFalse(it, it in result.promptSection) }
        assertEquals(listOf(MemoryDedupeTarget(false, "long-term fact", emptyList(), "long-term fact")), result.dedupeTargets)
        assertNull(conversation.compressedSummary)
    }

    @Test
    fun residentBlocksUseEffectiveSourcesAndKeepMemoryChecksSeparate() {
        val mode = PromptInjection.ModeInjection(name = "writing", content = "模式资料")
        val assistant = Assistant(systemPrompt = "系统资料\r\n  \r\n正文\n## 标题\n规则", enableMemory = true,
            modeInjectionIds = setOf(mode.id), enabledSkills = setOf("drawing"))
        val resident = PromptInjection.RegexInjection(name = "setting", content = "世界书设定", constantActive = true)
        val book = Lorebook(entries = listOf(resident))
        val bank = Lorebook(entries = listOf(resident.copy(content = "浮现资料")),
            emergentMemoryOwnerKey = emergentMemoryAssistantOwnerKey(assistant.id))
        val settings = Settings.dummy().copy(modeInjections = listOf(mode), lorebooks = listOf(book, bank))
        val skills = listOf("drawing", "disabled").map { SkillMetadata(it, "description", skillDir = File("unused")) }
        val reads = mutableListOf<String>()
        val result = compressionKnownContext(settings, assistant.copy(lorebookIds = setOf(book.id, bank.id)),
            Conversation(assistantId = assistant.id, messageNodes = emptyList()),
            listOf(AssistantMemory(1, "长期资料")), skills, null) { name ->
            reads += name
            "画".repeat(2_000) + "超限尾部"
        }
        assertEquals(listOf("drawing"), reads)
        assertFalse("超限尾部" in result.promptSection)
        val positions = listOf("系统资料", "模式资料", "画".repeat(2_000), "长期资料", "浮现资料", "世界书设定")
            .map { result.promptSection.indexOf(it) }
        assertTrue(positions.first() >= 0 && positions.zipWithNext().all { (a, b) -> a < b })
        assertEquals(listOf("长期资料", "浮现资料"), result.dedupeTargets.map { it.body })
        val blocks = result.residentPromptTargets
        assertEquals(listOf("resident_system", "resident_mode", "resident_skill", "resident_lore"),
            blocks.map { it.source }.distinct())
        assertEquals(listOf("系统资料", "正文", "## 标题\n规则"),
            blocks.filter { it.source == "resident_system" }.map { it.body })
        assertEquals(List(5) { ResidentPromptTarget("resident_skill", "drawing", "画".repeat(400)) },
            blocks.filter { it.source == "resident_skill" })
        assertEquals(ResidentPromptTarget("resident_lore", "setting", resident.content), blocks.last())
    }

    @Test
    fun `disabled memory and unrelated modes skills do not enter the reference`() {
        val assistant = Assistant(systemPrompt = "persona")
        val result = compressionKnownContext(Settings.dummy(), assistant,
            Conversation(assistantId = assistant.id, messageNodes = emptyList()),
            listOf(AssistantMemory(1, "private memory")),
            listOf(SkillMetadata("disabled", "private skill", skillDir = File("unused"))), null)
        assertTrue("persona" in result.promptSection)
        assertFalse("private memory" in result.promptSection)
        assertFalse("private skill" in result.promptSection)
        assertTrue(result.dedupeTargets.isEmpty())
    }
}
