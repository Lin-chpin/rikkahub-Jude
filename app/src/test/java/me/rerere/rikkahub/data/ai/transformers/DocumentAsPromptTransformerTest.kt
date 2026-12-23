package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentAsPromptTransformerTest {
    private fun msg(role: MessageRole) = UIMessage(role = role, parts = emptyList())

    @Test
    fun smallDocumentsNeverFoldEvenWhenOld() {
        val messages = listOf(
            msg(MessageRole.USER),
            msg(MessageRole.ASSISTANT),
            msg(MessageRole.USER),
            msg(MessageRole.ASSISTANT),
            msg(MessageRole.USER),
            msg(MessageRole.ASSISTANT),
        )
        assertFalse(shouldFoldHistoricalDocument(0, messages, MAX_INLINE_HISTORICAL_DOC_BYTES))
    }

    @Test
    fun largeDocumentStaysInlineWithinTwoUserTurnsAndFoldsAfterward() {
        val largeSize = MAX_INLINE_HISTORICAL_DOC_BYTES + 1
        val oneTurnAfter = listOf(
            msg(MessageRole.USER),
            msg(MessageRole.ASSISTANT),
            msg(MessageRole.USER),
            msg(MessageRole.ASSISTANT),
        )
        assertFalse(shouldFoldHistoricalDocument(0, oneTurnAfter, largeSize))

        val twoTurnsAfter = oneTurnAfter + msg(MessageRole.USER)
        assertTrue(shouldFoldHistoricalDocument(0, twoTurnsAfter, largeSize))

        val noAssistantReplyYet = listOf(
            msg(MessageRole.USER),
            msg(MessageRole.USER),
            msg(MessageRole.USER),
        )
        assertFalse(shouldFoldHistoricalDocument(0, noAssistantReplyYet, largeSize))
    }

    @Test
    fun formatDocumentSizeUsesReadableUnits() {
        assertEquals("512 B", formatDocumentSize(512))
        assertEquals("250 KB", formatDocumentSize(250L * 1024L))
        assertEquals("1.5 MB", formatDocumentSize(1536L * 1024L))
    }
}
