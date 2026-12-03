package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MomentsReplyScopeResolverTest {
    private val assistant = Assistant(allowConversationSystemPrompt = true)
    private val sharedConversation = Conversation(assistantId = assistant.id, messageNodes = emptyList())
    private val independentConversation = sharedConversation.copy(
        id = Uuid.random(),
        customSystemPrompt = "An independent persona",
    )

    @Test
    fun independentScopeGetsItsOwnConversationAndDoesNotFallBackToAssistantHistory() = runBlocking {
        val resolver = MomentsReplyScopeResolver(
            getConversation = { independentConversation.takeIf { conversation -> conversation.id == it } },
            getRecentConversation = { error("Independent scope must use its own conversation") },
            getCompatibleConversation = { error("Independent scope must use its own conversation") },
        )
        val result = resolver.resolve(independentConversation.id, listOf(assistant))
        assertEquals(assistant, result?.assistant)
        assertEquals(independentConversation, result?.conversation)
        assertEquals(independentConversation.id, result?.notificationConversationId)
    }

    @Test
    fun ordinaryScopeSelectsCompatibleConversationWhenMostRecentIsIndependent() = runBlocking {
        val resolver = MomentsReplyScopeResolver(
            getConversation = { null },
            getRecentConversation = { independentConversation },
            getCompatibleConversation = { sharedConversation },
        )
        val result = resolver.resolve(assistant.id, listOf(assistant))
        assertEquals(sharedConversation, result?.conversation)
        assertEquals(sharedConversation.id, result?.notificationConversationId)
    }

    @Test
    fun assistantWithNoHistoryGetsEmptyContextAndNoPersistedNotificationTarget() = runBlocking {
        val resolver = MomentsReplyScopeResolver(
            getConversation = { null },
            getRecentConversation = { null },
            getCompatibleConversation = { error("No recent conversation means no persisted context") },
        )
        val result = resolver.resolve(assistant.id, listOf(assistant))
        assertNotNull(result)
        assertEquals(assistant.id, result?.conversation?.assistantId)
        assertTrue(result?.conversation?.messageNodes?.isEmpty() == true)
        assertNull(result?.notificationConversationId)
    }

    @Test
    fun independentConversationThatNowUsesTheSharedScopeIsNotReadByItsOldScope() = runBlocking {
        val resolver = MomentsReplyScopeResolver(
            getConversation = { independentConversation },
            getRecentConversation = { error("Old independent scope must not fall back to shared history") },
            getCompatibleConversation = { error("Old independent scope must not fall back to shared history") },
        )
        assertNull(resolver.resolve(independentConversation.id, listOf(assistant.copy(allowConversationSystemPrompt = false))))
        assertNull(resolver.resolve(independentConversation.id, listOf(assistant.copy(momentsEnabled = false))))
    }
}
