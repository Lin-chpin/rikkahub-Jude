package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.emergentMemoryAssistantOwnerKey
import me.rerere.rikkahub.data.model.emergentMemoryConversationOwnerKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class EmergentMemoryInjectionTest {
    @Test
    fun normalScopeUsesSelectedAssistantMemoryAndManualBooksOnly() {
        val fixture = fixture()
        val assistant = fixture.assistant.copy(lorebookIds = fixture.books.mapTo(mutableSetOf()) { it.id })
        assertEquals(setOf(fixture.manual.id, fixture.assistantBook.id), resolveEffectiveLorebookIds(
            assistant, fixture.books, fixture.conversationId, emptySet(), false,
        ))
        assertTrue(resolveEffectiveLorebookIds(assistant.copy(lorebookIds = emptySet()), fixture.books,
            fixture.conversationId, emptySet(), false).isEmpty())
    }

    @Test
    fun independentPersonaAutomaticallyLoadsOnlyItsOwnConversationMemoryWithoutCustomSelection() {
        val fixture = fixture()
        val assistant = fixture.assistant.copy(lorebookIds = fixture.books.mapTo(mutableSetOf()) { it.id })
        assertEquals(setOf(fixture.manual.id, fixture.conversationBook.id), resolveEffectiveLorebookIds(
            assistant, fixture.books, fixture.conversationId, emptySet(), true,
        ))
        assertEquals(setOf(fixture.manual.id, fixture.foreignBook.id), resolveEffectiveLorebookIds(
            assistant, fixture.books, fixture.otherConversationId, emptySet(), true,
        ))
    }

    @Test
    fun conversationSelectionAllowsDeselectingItsOwnMemoryButNeverSelectingForeignMemory() {
        val fixture = fixture()
        val assistant = fixture.assistant.copy(allowConversationPromptInjection = true)
        val allIds = fixture.books.mapTo(mutableSetOf()) { it.id }
        assertEquals(setOf(fixture.manual.id, fixture.conversationBook.id), resolveEffectiveLorebookIds(
            assistant, fixture.books, fixture.conversationId, allIds, true,
        ))
        assertEquals(setOf(fixture.manual.id), resolveEffectiveLorebookIds(
            assistant, fixture.books, fixture.conversationId, allIds - fixture.conversationBook.id, true,
        ))
        assertEquals(setOf(fixture.manual.id, fixture.assistantBook.id), resolveEffectiveLorebookIds(
            assistant, fixture.books, fixture.conversationId, allIds, false,
        ))
    }

    @Test
    fun missingConversationIdentityAndDisabledBooksNeverInjectConversationMemory() {
        val fixture = fixture()
        val assistant = fixture.assistant.copy(lorebookIds = setOf(fixture.manual.id, fixture.assistantBook.id))
        assertEquals(setOf(fixture.manual.id), resolveEffectiveLorebookIds(assistant, fixture.books, null, emptySet(), true))
        assertEquals(setOf(fixture.manual.id), resolveEffectiveLorebookIds(assistant,
            fixture.books.map { if (it.id == fixture.conversationBook.id) it.copy(enabled = false) else it },
            fixture.conversationId, emptySet(), true))
    }

    @Test
    fun triggeredMemoryIsWrappedOnlyInRequestCopyAndManualLoreRemainsUnwrapped() {
        val fixture = fixture()
        val memoryEntry = PromptInjection.RegexInjection(
            name = "海边约定", content = "阿岚和小雨约好周五去海边。", keywords = listOf("海边"),
            position = InjectionPosition.AT_DEPTH, injectDepth = 2, scanDepth = 4, role = MessageRole.USER,
        )
        val ordinaryEntry = memoryEntry.copy(id = Uuid.random(), name = "manual", content = "ordinary lore")
        val ownBook = fixture.conversationBook.copy(entries = listOf(memoryEntry))
        val manualBook = fixture.manual.copy(entries = listOf(ordinaryEntry))
        val assistant = fixture.assistant.copy(lorebookIds = setOf(manualBook.id, fixture.assistantBook.id))
        val messages = listOf(UIMessage.system("stable persona"), UIMessage.user("我们再聊聊海边吧"))
        val result = transformMessages(
            messages, assistant, emptyList(), listOf(ownBook, manualBook, fixture.assistantBook),
            conversationId = fixture.conversationId, hasActiveConversationSystemPrompt = true,
        )
        val content = result.flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        assertTrue("[相关回忆浮现 · 非用户当前发言，仅作背景参考]\n事件：海边约定\n${memoryEntry.content}" in content)
        assertTrue("ordinary lore" in content)
        assertFalse("事件：manual" in content)
        assertEquals("阿岚和小雨约好周五去海边。", ownBook.entries.single().content)
        assertEquals(messages.first(), result.first { it.role == MessageRole.SYSTEM })
        assertEquals("我们再聊聊海边吧", messages.last().toText())
    }

    @Test
    fun unmatchedOrDisabledMemoryEntriesProduceNoRequestInjection() {
        val fixture = fixture()
        val entry = PromptInjection.RegexInjection(name = "海边", content = "private event", keywords = listOf("海边"))
        val messages = listOf(UIMessage.user("工作怎么样"))
        val book = fixture.conversationBook.copy(entries = listOf(entry))
        assertEquals(messages, transformMessages(messages, fixture.assistant, emptyList(), listOf(book),
            conversationId = fixture.conversationId, hasActiveConversationSystemPrompt = true))
        assertTrue(collectInjections(listOf(UIMessage.user("海边")), fixture.assistant, emptyList(),
            listOf(book.copy(enabled = false)), conversationId = fixture.conversationId,
            hasActiveConversationSystemPrompt = true).isEmpty())
    }

    private fun fixture(): Fixture {
        val assistant = Assistant()
        val conversationId = Uuid.random()
        val otherConversationId = Uuid.random()
        return Fixture(
            assistant, conversationId, otherConversationId, Lorebook(name = "manual"),
            Lorebook(name = "assistant", emergentMemoryOwnerKey = emergentMemoryAssistantOwnerKey(assistant.id)),
            Lorebook(name = "conversation", emergentMemoryOwnerKey = emergentMemoryConversationOwnerKey(conversationId)),
            Lorebook(name = "foreign conversation", emergentMemoryOwnerKey = emergentMemoryConversationOwnerKey(otherConversationId)),
            Lorebook(name = "foreign assistant", emergentMemoryOwnerKey = emergentMemoryAssistantOwnerKey(Uuid.random())),
        )
    }

    private data class Fixture(
        val assistant: Assistant,
        val conversationId: Uuid,
        val otherConversationId: Uuid,
        val manual: Lorebook,
        val assistantBook: Lorebook,
        val conversationBook: Lorebook,
        val foreignBook: Lorebook,
        val foreignAssistantBook: Lorebook,
    ) {
        val books get() = listOf(manual, assistantBook, conversationBook, foreignBook, foreignAssistantBook)
    }
}
